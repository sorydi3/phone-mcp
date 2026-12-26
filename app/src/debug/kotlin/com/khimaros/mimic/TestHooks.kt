package com.khimaros.mimic

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

// debug builds only: lets the e2e suite put the app into states no client can reach
// on cue. it changes surfaces and revokes clients while a prompt covers the ui, stops
// requests at the authorization boundary, and breaks a pref. it holds no logic of its own: what is
// tested is always the shipped code. answers like CommandReceiver does.
class TestHooks : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val ctx = context.applicationContext
        val get = { k: String -> intent.getStringExtra(k) ?: "" }
        val result = try {
            Commands.Result(true, run(ctx, get), null)
        } catch (e: Exception) {
            Commands.Result(false, null, e.toString())
        }
        resultData = Base64.encodeToString(result.toJson().toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
    }

    private fun run(ctx: Context, get: (String) -> String): JSONObject = when (val op = get("op")) {
        "surface" -> {
            set(ctx, get("surface"), get("value") == "true")
            JSONObject()
        }
        "rules" -> JSONObject().put("rules", JSONArray(Permissions.rules(ctx, get("id")).map { "${it.allow} ${it.cls} ${it.target}" }))
        "break_approval" -> {
            breakApproval(ctx, get("value") == "true")
            JSONObject()
        }
        "hold" -> {
            hold()
            JSONObject()
        }
        "release" -> {
            release(ctx, get("surface"), get("client"))
            JSONObject()
        }
        "revoke" -> JSONObject().put("found", TokenStore.revoke(ctx, get("id")))
        "late_pair" -> latePair(ctx, get("revoke"), get("code"))
        "late_run" -> lateRun(ctx, get("id"), get("revoke") == "true", get("package"))
        "late_answer" -> offMain { lateAnswer(ctx, get("revoke"), get("at"), get("code")) }
        "race_pair" -> racePair(ctx)
        "locked_changes" -> lockedChanges(ctx)
        else -> throw IllegalArgumentException("unknown op: $op")
    }

    private fun set(ctx: Context, surface: String, value: Boolean) = when (surface) {
        "intents" -> AppState.setIntents(ctx, value)
        "http" -> AppState.setHttp(ctx, value)
        "mcp" -> AppState.setMcp(ctx, value)
        else -> throw IllegalArgumentException("unknown surface: $surface")
    }

    private fun offAndOn(ctx: Context, surface: String) {
        set(ctx, surface, false)
        set(ctx, surface, true)
    }

    // give the approval pref (AppState's PREFS and KEY_APPROVAL) the wrong type, so
    // that reading it throws a ClassCastException, as SharedPreferences documents: an
    // error no handler expects. false removes it, which is back to the default, on.
    private fun breakApproval(ctx: Context, broken: Boolean) {
        val edit = ctx.getSharedPreferences("state", Context.MODE_PRIVATE).edit()
        if (broken) edit.putString("require_approval", "broken") else edit.remove("require_approval")
        edit.apply()
    }

    // take the authorization lock and keep it, so every request stops where it next
    // tries to act. release switches a surface off and on, or revokes a client (if one
    // is given), before letting go: the revocation then falls exactly between a
    // request's last step and its next.
    private fun hold() {
        val held = CountDownLatch(1)
        val done = CountDownLatch(1)
        released = done
        holder = Thread {
            Access.exclusive {
                held.countDown()
                if (done.await(HOLD_MAX_S, TimeUnit.SECONDS)) onRelease?.invoke()
            }
        }.also { it.start() }
        check(held.await(WAIT_S, TimeUnit.SECONDS)) { "could not take the lock" }
    }

    private fun release(ctx: Context, surface: String = "", client: String = "") {
        val thread = checkNotNull(holder) { "nothing is held" }
        check(thread.isAlive) { "the hold timed out" }
        onRelease = {
            if (surface.isNotEmpty()) offAndOn(ctx, surface)
            if (client.isNotEmpty()) TokenStore.revoke(ctx, client)
        }
        released?.countDown()
        thread.join(WAIT_S * 1000)
        check(!thread.isAlive) { "still holding the lock" }
        holder = null
    }

    // redeem a code on a permit that was valid when checked, and is revoked (or not)
    // before the redemption. this is the gap a request over the network can only hit
    // by luck.
    private fun latePair(ctx: Context, revoke: String, code: String): JSONObject {
        val generation = Access.Generation()
        val permit = checkNotNull(Access.Arrival(generation).permit(ctx, Surface.HTTP)) { "http is off" }
        permit.check()
        when (revoke) {
            "listener" -> generation.retire()
            "surface" -> offAndOn(ctx, "http")
            "none" -> {}
            else -> throw IllegalArgumentException("unknown revoke: $revoke")
        }
        val out = JSONObject()
        return try {
            val record = TokenStore.redeem(permit, ctx, code, System.currentTimeMillis(), "late")
            out.put("revoked", false).put("minted", record != null)
        } catch (_: Access.Revoked) {
            out.put("revoked", true).put("minted", false)
        }
    }

    // launch an app for a client whose token has been matched, and who is then revoked
    // (or not) before the command is admitted. the client is set to allow-all, so
    // nothing but its revocation can stop the command.
    private fun lateRun(ctx: Context, id: String, revoke: Boolean, pkg: String): JSONObject {
        check(TokenStore.setMode(ctx, id, Defaults.MODE_ALLOW_ALL)) { "no such client" }
        val record = TokenStore.list(ctx).first { it.id == id }
        val permit = checkNotNull(Access.Arrival().permit(ctx, Surface.HTTP)) { "http is off" }.forClient(ctx, record)
        permit.check()
        if (revoke) TokenStore.revoke(ctx, id)
        val get = { k: String -> if (k == Extras.PACKAGE) pkg else null }
        val out = JSONObject()
        return try {
            val result = Commands.runGuarded(ctx, Cmd.LAUNCH, get, record, 0, permit)
            out.put("revoked", false).put("ran", result.ok)
        } catch (_: Access.Revoked) {
            out.put("revoked", true).put("ran", false)
        }
    }

    // pair, then send the answer the way the server does, over a socket of our own,
    // with a revocation right before the response-admission point, or right after it
    // and before the first byte is written. says how sending ended, and whether the
    // token reached the other end.
    private fun lateAnswer(ctx: Context, revoke: String, at: String, code: String): JSONObject {
        check(at == "before" || at == "after") { "unknown point: $at" }
        val generation = Access.Generation()
        val permit = checkNotNull(Access.Arrival(generation).permit(ctx, Surface.HTTP)) { "http is off" }
        val record = checkNotNull(TokenStore.redeem(permit, ctx, code, System.currentTimeMillis(), "late")) { "bad code" }
        // on a thread of its own, as from the ui: it hangs here if sending holds the lock.
        val strike = {
            offMain {
                when (revoke) {
                    "client" -> TokenStore.revoke(ctx, record.id)
                    "listener" -> generation.retire()
                    "surface" -> offAndOn(ctx, "http")
                    "none" -> {}
                    else -> throw IllegalArgumentException("unknown revoke: $revoke")
                }
            }
        }
        return ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            Socket(server.inetAddress, server.localPort).use { peer ->
                peer.soTimeout = (WAIT_S * 1000).toInt()
                val client = Tapped(server.accept()) { if (at == "after") strike() }
                val outcome = client.use {
                    if (at == "before") strike()
                    try {
                        HostService.respondBytes(it, "200 OK", record.token.toByteArray(Charsets.UTF_8),
                            "text/plain", permit.forClient(ctx, record))
                        "sent"
                    } catch (_: Access.Revoked) {
                        "refused"
                    } catch (_: IOException) {
                        "cancelled"
                    }
                }
                val received = String(peer.getInputStream().readBytes(), Charsets.UTF_8)
                JSONObject().put("outcome", outcome).put("delivered", record.token in received)
            }
        }
    }

    // a socket that runs beforeWrite when it is asked for its output, which the server
    // does once the response is admitted.
    private class Tapped(private val real: Socket, private val beforeWrite: () -> Unit) : Socket() {
        override fun getOutputStream(): OutputStream {
            beforeWrite()
            return real.getOutputStream()
        }

        override fun close() = real.close()
    }

    // revoke one client while another pairs, many times over. "back": revoked clients
    // that are valid again; "lost": paired clients that are not.
    private fun racePair(ctx: Context): JSONObject {
        var back = 0
        var lost = 0
        repeat(RACES) {
            val victim = TokenStore.mintLegacy(ctx, "victim")
            val code = TokenStore.startPairing(System.currentTimeMillis())
            val permit = checkNotNull(Access.Arrival().permit(ctx, Surface.HTTP)) { "http is off" }
            val start = CyclicBarrier(2)
            val pairing = FutureTask(Callable {
                start.await()
                TokenStore.redeem(permit, ctx, code, System.currentTimeMillis(), "racer")
            })
            Thread(pairing).start()
            start.await()
            TokenStore.revoke(ctx, victim.id)
            val paired = checkNotNull(pairing.get(WAIT_S, TimeUnit.SECONDS)) { "did not pair" }
            if (TokenStore.verify(ctx, victim.token)) back++
            if (!TokenStore.verify(ctx, paired.token)) lost++
            TokenStore.revoke(ctx, paired.id)
        }
        return JSONObject().put("races", RACES).put("back", back).put("lost", lost)
    }

    // the same without luck: for each kind of change to the token list, whether it
    // waits while someone else has the lock, and takes effect once they let go.
    private fun lockedChanges(ctx: Context): JSONObject {
        val original = TokenStore.list(ctx).map { it.id }
        val client = TokenStore.mintLegacy(ctx, "locked")
        val changes = listOf<Pair<String, () -> Any>>(
            "mint" to { TokenStore.mintLegacy(ctx, "locked") },
            "mode" to { TokenStore.setMode(ctx, client.id, Defaults.MODE_ALLOW_ALL) },
            "revoke" to { TokenStore.revoke(ctx, client.id) },
        )
        val out = JSONObject()
        for ((name, change) in changes) {
            hold()
            val before = TokenStore.list(ctx)
            val thread = Thread { change() }.also { it.start() }
            thread.join(SETTLE_MS)
            val waited = thread.isAlive && TokenStore.list(ctx) == before
            release(ctx)
            thread.join(WAIT_S * 1000)
            out.put(name, waited && TokenStore.list(ctx) != before)
        }
        for (r in TokenStore.list(ctx)) if (r.id !in original) TokenStore.revoke(ctx, r.id)
        return out
    }

    // broadcasts arrive on the main thread, where android refuses network use.
    private fun <T> offMain(block: () -> T): T {
        val task = FutureTask(Callable { block() })
        Thread(task).start()
        return task.get(WAIT_S, TimeUnit.SECONDS)
    }

    // a manifest receiver is a new object for each broadcast; the state is not.
    private companion object {
        const val HOLD_MAX_S = 30L
        const val WAIT_S = 5L
        const val SETTLE_MS = 300L
        const val RACES = 50

        @Volatile var holder: Thread? = null
        @Volatile var released: CountDownLatch? = null
        @Volatile var onRelease: (() -> Unit)? = null
    }
}
