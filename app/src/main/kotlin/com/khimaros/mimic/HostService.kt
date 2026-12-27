package com.khimaros.mimic

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

// foreground service hosting the localhost surfaces. it binds a single token-
// gated http server on loopback (or a vpn tunnel address, never anything else; see
// Net) and routes by path: /v1/* is the rest surface, /mcp is the in-app mcp
// endpoint. each route also checks its surface's toggle, so the two can be enabled
// independently while sharing one socket. zero deps: a tiny hand-rolled http/1.1
// over java.net.
class HostService : Service() {

    // one generation of the server: a listening socket, the connections it accepted,
    // and the workers serving them. they are retired together, so nothing accepted on
    // an address outlives the listener on it.
    private class Listener(val server: ServerSocket, val bound: String, private val onUnreachable: () -> Unit) {
        val workers = Executors.newFixedThreadPool(WORKERS)
        private val clients = HashSet<Socket>()
        private val generation = Access.Generation()

        // null if this generation is already retired: the caller closes the socket.
        fun track(client: Socket): Access.Arrival? = Access.exclusive {
            if (generation.isRetired()) {
                null
            } else {
                clients.add(client)
                Access.Arrival(generation) { reachable() }
            }
        }

        fun release(client: Socket) {
            Access.exclusive { clients.remove(client) }
        }

        // whether the address is still allowed; reconcile may not have run yet.
        private fun reachable(): Boolean = Net.isBindAllowed(bound).also { if (!it) onUnreachable() }

        // for good, and under the lock that requests act under (see Access): once this
        // returns, none of them changes state or is admitted to run a command. closing
        // a socket ends a blocked read or write on it; interrupting the workers ends a
        // wait for approval and any multi-step command.
        fun retire() {
            generation.retire()  // from here on, track adds none
            val open = Access.exclusive { clients.toList().also { clients.clear() } }
            try { server.close() } catch (_: Exception) {}
            for (client in open) {
                try { client.close() } catch (_: Exception) {}
            }
            workers.shutdownNow()
        }
    }

    // the listener (this and boundAddress) changes only on the main thread.
    private var listener: Listener? = null
    private var destroyed = false

    private val main = Handler(Looper.getMainLooper())
    private val recheck = Runnable { reconcile() }

    // delivered on the main thread (see onCreate).
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = reconcile()
        override fun onLost(network: Network) = reconcile()
        override fun onLinkPropertiesChanged(network: Network, props: LinkProperties) = reconcile()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // a request leaves vpns out unless told otherwise.
        val anyNetwork = NetworkRequest.Builder()
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        // if this is refused, the timed recheck in reconcile still runs.
        try {
            getSystemService(ConnectivityManager::class.java)
                .registerNetworkCallback(anyNetwork, networkCallback, main)
        } catch (_: RuntimeException) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // with no surface to serve (toggled off, or a START_STICKY restart after the
        // prefs changed), shut down and drop the notification rather than linger.
        if (!serving()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        reconcile()
        startForegroundNotice()
        return START_STICKY
    }

    override fun onDestroy() {
        try {
            getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkCallback)
        } catch (_: RuntimeException) {}
        destroyed = true
        main.removeCallbacksAndMessages(null)
        closeListener()
        super.onDestroy()
    }

    private fun serving(): Boolean = AppState.http(this) || AppState.mcp(this)

    // make the listener match the saved address and the live interfaces: on the
    // saved address while that is allowed, on loopback while it is not. runs at
    // start, on every network change, and on a timer while a vpn address is saved.
    // the timer is there because android reports only the networks it manages and
    // lets this app see: not a tailscaled tunnel on a rooted device, a vpn this app
    // is excluded from, or an address added to some other interface.
    private fun reconcile() {
        main.removeCallbacks(recheck)
        if (destroyed || !serving()) return
        val saved = AppState.bindAddress(this)
        val target = if (Net.isBindAllowed(saved)) saved else Net.LOOPBACK
        val before = boundAddress
        if (listener == null || before != target) startListener(target)
        if (boundAddress != before) updateNotice()
        if (!Net.isLoopback(saved) || listener == null) main.postDelayed(recheck, Host.BIND_RECHECK_MS)
    }

    // close whatever is open, then bind addr, or loopback if that fails. if both
    // fail there is no listener, and the state says so.
    private fun startListener(addr: String) {
        closeListener()
        val (socket, bound) = bind(addr) ?: bind(Net.LOOPBACK) ?: return
        val opened = Listener(socket, bound) { main.post(recheck) }
        listener = opened
        publish(bound)
        Thread { accept(opened) }.also { it.isDaemon = true; it.start() }
    }

    private fun closeListener() {
        listener?.retire()
        listener = null
        publish(null)
    }

    private fun accept(from: Listener) {
        while (true) {
            try {
                val client = from.server.accept()
                // retired between accept and here: retire() has not seen this one.
                val arrival = from.track(client)
                if (arrival == null) {
                    client.close()
                    break
                }
                from.workers.execute { work(from, client, arrival) }
            } catch (_: Exception) {
                break
            }
        }
        // if this is still the current listener, nobody closed it: it died, which
        // can happen when its address is removed. do not go on reporting it.
        main.post {
            if (listener === from) {
                closeListener()
                updateNotice()
                main.postDelayed(recheck, Host.BIND_RECHECK_MS)
            }
        }
    }

    // the last check before a socket opens, wherever the address came from: it
    // must be loopback, or on a vpn tunnel interface and no other, at this moment.
    private fun bind(addr: String): Pair<ServerSocket, String>? = if (!Net.isBindAllowed(addr)) null else try {
        ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getByName(addr), Host.PORT))
        } to addr
    } catch (_: Exception) {
        null
    }

    private fun work(from: Listener, client: Socket, arrival: Access.Arrival) {
        try {
            client.use { serve(it, arrival) }
        } catch (_: IOException) {
            // the peer, or the network under it, can go away at any point; or the
            // request was revoked (Access.Revoked), and gets no answer.
        } catch (_: InterruptedException) {
            // the listener was retired while the request was waiting.
        } finally {
            from.release(client)
        }
    }

    private fun serve(client: Socket, arrival: Access.Arrival) {
        try {
            val request = parseRequest(client.getInputStream())
            // this only decides whether to look at the request. what it goes on to do
            // is checked again as it is done, and as it is answered, by its permit.
            arrival.check()
            if (request == null) respond(client, "400 Bad Request", error("malformed or oversized request"))
            else route(request, client, arrival)
        } catch (e: IOException) {
            throw e
        } catch (e: InterruptedException) {
            throw e
        } catch (_: Throwable) {
            // anything uncaught on a worker would take the whole process down, the
            // accessibility service included. a response is the last thing written,
            // so none has been started here.
            arrival.check()
            respond(client, "500 Internal Server Error", error("internal error"))
        }
    }

    // a permit is for one surface: switching that surface off revokes the request,
    // even while the other one keeps the listener up. past the token check it is also
    // for one client: revoking that client revokes the request.
    private fun route(req: Request, client: Socket, arrival: Access.Arrival) {
        // unauthenticated liveness; it does not say what is listening.
        if (req.method == "GET" && req.path == "/healthz")
            return respond(client, "200 OK", JSONObject().put("ok", true).toString())
        // pairing is unauthenticated by design: it is how a client without a token
        // obtains one, and it only succeeds while a gui-opened window is active.
        if (req.method == "POST" && req.path == "/pair") return pair(req, client, arrival)
        // everything past here needs a valid token, unknown routes included.
        val record = TokenStore.find(this, req.token())
            ?: return respond(client, "401 Unauthorized", error("unauthorized: bad or missing token"))
        when {
            req.path == "/mcp" && req.method == "POST" -> {
                val permit = arrival.permit(this, Surface.MCP)?.forClient(this, record)
                    ?: return respond(client, "403 Forbidden", error("mcp surface disabled"))
                val (status, body) = Mcp.handle(this, req.body, record, permit)
                respond(client, status, body, permit)
            }
            req.path.startsWith("/v1/") -> {
                val permit = arrival.permit(this, Surface.HTTP)?.forClient(this, record)
                    ?: return respond(client, "403 Forbidden", error("http surface disabled"))
                rest(req, client, record, permit)
            }
            else -> respond(client, "404 Not Found", error("no such route: ${req.path}"))
        }
    }

    // /v1/status (GET) or /v1/<cmd> (POST with a json body of arguments). binary
    // payloads (screenshot) are returned as raw image bytes; everything else as
    // the json envelope.
    private fun rest(req: Request, client: Socket, record: TokenStore.Record, permit: Access.Permit) {
        val cmd = req.path.removePrefix("/v1/").uppercase()
        val args = if (req.body.isBlank()) JSONObject() else parseJsonObject(req.body)
            ?: return respond(client, "400 Bad Request", error("malformed json: expected an object"))
        val get = { k: String -> req.query[k] ?: if (args.has(k) && !args.isNull(k)) args.get(k).toString() else null }
        val promptBy = SystemClock.uptimeMillis() + Defaults.PROMPT_TIMEOUT_HTTP_MS
        val result = Commands.runGuarded(this, cmd, get, record, promptBy, permit)
        val data = result.data
        if (result.ok && data is ByteArray) {
            respondBytes(client, "200 OK", data, imageMime(get(Extras.FORMAT)), permit)
        } else {
            respond(client, "200 OK", result.toJson().toString(), permit)
        }
    }

    private fun imageMime(format: String?): String =
        if (format == "jpeg" || format == "jpg") "image/jpeg" else "image/png"

    // redeem a one-time code (json body or query) for a fresh per-client token. this
    // serves both surfaces, so the permit lasts while either one stays on. the answer
    // carries the token, so it goes out on the new client's own permit: if that client
    // is revoked before the answer is admitted, the token is not sent. if only the
    // request is revoked by then, the client stays in the ui's list, with a token
    // nobody was given.
    private fun pair(req: Request, client: Socket, arrival: Access.Arrival) {
        val permit = arrival.permit(this, Surface.HTTP, Surface.MCP)
            ?: return respond(client, "403 Forbidden", error("http and mcp surfaces disabled"))
        val args = parseJsonObject(req.body) ?: JSONObject()
        val code = args.optString(Extras.CODE).ifEmpty { req.query[Extras.CODE] ?: "" }
        val label = args.optString(Extras.LABEL).ifEmpty { req.query[Extras.LABEL] ?: "" }
        val rec = TokenStore.redeem(permit, this, code, System.currentTimeMillis(), label)
            ?: return respond(client, "401 Unauthorized", error("invalid or expired pairing code"))
        val data = JSONObject().put("token", rec.token).put("id", rec.id).put("label", rec.label)
        val answer = Commands.Result(true, data, null).toJson().toString()
        respond(client, "200 OK", answer, permit.forClient(this, rec))
    }

    // ---- minimal http ----

    private data class Request(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val body: String,
    ) {
        // header only: a token in the url would leak into logs and history.
        fun token(): String? = headers[Host.TOKEN_HEADER]
    }

    // null if the request is malformed, cut short, or over the Host.MAX_* limits. the
    // limits matter because this runs before the token check: without them anyone who
    // can connect could exhaust the app's memory.
    private fun parseRequest(input: InputStream): Request? {
        val line = readLine(input) ?: return null
        val parts = line.split(' ')
        if (parts.size < 2) return null
        val rawPath = parts[1]
        val path = rawPath.substringBefore('?')
        val query = parseQuery(rawPath.substringAfter('?', ""))
        val headers = HashMap<String, String>()
        var lines = 0
        while (true) {
            val h = readLine(input) ?: return null
            if (h.isEmpty()) break
            if (++lines > Host.MAX_HEADERS) return null
            val i = h.indexOf(':')
            if (i > 0) headers[h.substring(0, i).trim().lowercase()] = h.substring(i + 1).trim()
        }
        val length = headers["content-length"]?.let { it.toIntOrNull() ?: return null } ?: 0
        if (length !in 0..Host.MAX_BODY_BYTES) return null
        val body = readBody(input, length) ?: return null
        return Request(parts[0].uppercase(), path, query, headers, body)
    }

    private fun parseQuery(raw: String): Map<String, String> = raw.split('&')
        .filter { it.contains('=') }
        .associate {
            val k = Uri.decode(it.substringBefore('='))
            val v = Uri.decode(it.substringAfter('='))
            k to v
        }

    // null at the end of the input, or for a line over the limit.
    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c == -1) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) {
                if (sb.isNotEmpty() && sb.last() == '\r') sb.deleteCharAt(sb.length - 1)
                return sb.toString()
            }
            if (sb.length >= Host.MAX_LINE_CHARS) return null
            sb.append(c.toChar())
        }
    }

    // null if the input ends early.
    private fun readBody(input: InputStream, length: Int): String? {
        val buf = ByteArray(length)
        var off = 0
        while (off < length) {
            val n = input.read(buf, off, length - off)
            if (n < 0) return null
            off += n
        }
        return String(buf, Charsets.UTF_8)
    }

    // whatever a request was permitted to do is answered on its permit. without one,
    // the answer is a refusal or liveness, and gives nothing away.
    private fun respond(client: Socket, status: String, body: String, permit: Access.Permit? = null) =
        respondBytes(client, status, body.toByteArray(Charsets.UTF_8), "application/json", permit)

    private fun error(message: String): String =
        Commands.Result(false, null, message).toJson().toString()

    // ---- foreground notification ----

    private fun startForegroundNotice() {
        val notification = notice()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    // show a changed address. not startForeground, which android may refuse from
    // the background; and not once the surfaces are off, or it would outlive them.
    private fun updateNotice() {
        if (serving()) getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notice())
    }

    private fun notice(): Notification {
        val channelId = "host"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            if (mgr.getNotificationChannel(channelId) == null) {
                mgr.createNotificationChannel(
                    NotificationChannel(channelId, "host server", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
        val surfaces = buildList {
            if (AppState.http(this@HostService)) add("http")
            if (AppState.mcp(this@HostService)) add("mcp")
        }.joinToString("+").ifEmpty { "idle" }
        val text = boundAddress?.let { "serving $surfaces on $it:${Host.PORT}" }
            ?: "not listening: could not open port ${Host.PORT}"
        // tapping the notification opens the app (to toggle surfaces, pair, etc).
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, channelId)
            .setContentTitle("mimic")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(openApp)
            .setOngoing(true)
            .build()
    }

    private fun publish(addr: String?) {
        boundAddress = addr
        onBoundChanged?.invoke()
    }

    companion object {
        private const val NOTIFICATION_ID = 1
        private const val WORKERS = 4  // per listener

        // where the server is listening now, or null if it is not. this, and not
        // the saved AppState.bindAddress, is what to show, report, and copy.
        @Volatile
        var boundAddress: String? = null
            private set

        // called on the main thread after boundAddress is set. main thread only.
        var onBoundChanged: (() -> Unit)? = null

        // the one place a response is written. everything is serialized before the
        // permit admits it (see Access.Permit.deliver). a revocation after that closes
        // the socket, so what is not yet written never is; what was already handed to
        // the socket cannot be recalled.
        internal fun respondBytes(
            client: Socket, status: String, bytes: ByteArray, contentType: String, permit: Access.Permit?,
        ) {
            val head = ("HTTP/1.1 $status\r\nContent-Type: $contentType\r\n" +
                "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.UTF_8)
            val send = {
                val out = client.getOutputStream()
                out.write(head)
                out.write(bytes)
                out.flush()
            }
            if (permit == null) return send()
            permit.deliver(cancel = { try { client.close() } catch (_: IOException) {} }, send = send)
        }
    }
}

// parse a request body, or null if it is not a json object. the one place a body is
// parsed: org.json recurses, so deep nesting overflows the stack, and that is an
// Error, which `catch (e: Exception)` would let through to kill the process. org.json
// may also read NaN and Infinity, which are not json, and 1e999 as infinity, yet it
// refuses to write them back, so a body with a non-finite number is refused here.
internal fun parseJsonObject(body: String): JSONObject? = try {
    JSONObject(body).takeIf { isFinite(it) }
} catch (_: JSONException) {
    null
} catch (_: StackOverflowError) {
    null
}

private fun isFinite(value: Any?): Boolean = when (value) {
    is JSONObject -> value.keys().asSequence().all { isFinite(value.opt(it)) }
    is JSONArray -> (0 until value.length()).all { isFinite(value.opt(it)) }
    is Double -> !value.isNaN() && !value.isInfinite()
    else -> true
}
