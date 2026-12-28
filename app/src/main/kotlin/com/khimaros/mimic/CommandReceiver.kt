package com.khimaros.mimic

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Base64
import org.json.JSONObject
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

// the intents surface. parses an ordered broadcast, authenticates it, runs the
// command core, and writes a base64-json envelope into the broadcast result data
// so `am`/`termux-am broadcast` can return it. work runs off the main thread
// (goAsync) so blocking gesture dispatch does not deadlock the gesture callback.
// when the intents surface is stopped this receiver is disabled at the component
// level and is never invoked at all.
class CommandReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val ctx = context.applicationContext
        // both before queueing: time spent waiting counts.
        val arrival = Access.Arrival()
        val arrived = SystemClock.uptimeMillis()
        try {
            EXECUTOR.execute {
                val reply = try {
                    handle(ctx, intent, arrival, arrived)
                } catch (t: Throwable) {
                    failure(GENERIC_ERROR, t.message ?: t.toString())
                }
                try {
                    // the permit admits the reply before it is sent. finish() then hands it
                    // to android in one call: there is nothing to cancel in between, and it
                    // cannot be recalled.
                    if (reply.permit == null) send(pending, reply)
                    else reply.permit.deliver(cancel = {}) { send(pending, reply) }
                } catch (e: Access.Revoked) {
                    // only admission throws this, so the reply itself was not sent.
                    send(pending, failure(GENERIC_ERROR, e.message ?: "revoked"))
                }
            }
        } catch (_: RejectedExecutionException) {
            send(pending, failure(GENERIC_ERROR, Limits.BUSY_ERROR))
        }
    }

    // a serialized result, and the permit it is sent on (null for a refusal).
    private class Reply(val code: Int, val payload: String, val permit: Access.Permit?)

    private fun failure(code: Int, message: String) =
        Reply(code, envelope(Commands.Result(false, null, message)), null)

    private fun send(pending: PendingResult, reply: Reply) {
        pending.setResultCode(reply.code)
        pending.setResultData(reply.payload)
        pending.finish()
    }

    // throws Access.Revoked if the surface was switched off since the request arrived,
    // even if it is on again, or if the client was revoked; the broadcast then finishes
    // with that error.
    private fun handle(ctx: Context, intent: Intent, arrival: Access.Arrival, arrived: Long): Reply {
        // a broadcast can already be on its way when the receiver is disabled.
        val permit = arrival.permit(ctx, Surface.INTENTS)
            ?: return failure(GENERIC_ERROR, "intents surface disabled")
        // what is left of the broadcast window. android may kill the app if it is overrun.
        val endBy = arrived + Defaults.INTENTS_WINDOW_MS
        val left = { endBy - SystemClock.uptimeMillis() }
        if (left() <= 0) return failure(GENERIC_ERROR, "timed out behind other commands; nothing was done")
        // read when the command gets there, so after any wait for approval. longer waits and
        // gestures need the http surface. a wait is cut short here; a gesture would then be a
        // different one, so MimicService refuses it, by endBy, right before it is dispatched.
        // whatever the command, it does not start after endBy, nor does it wait for the audit
        // log for longer than that (see Commands.runGuarded).
        val get = { k: String ->
            val v = intent.getStringExtra(k)
            when (k) {
                Extras.TIMEOUT -> minOf(
                    v?.toDoubleOrNull() ?: Defaults.WAIT_INTENTS_MAX_S, Defaults.WAIT_INTENTS_MAX_S, left() / 1000.0,
                ).toString()
                else -> v
            }
        }
        if (!WallClock.ensureCoverage(ctx)) return failure(GENERIC_ERROR, WallClock.RETRY_ERROR)
        val action = Actions.shortName(intent.action)

        // pairing is intent-specific and unauthenticated (it is how a client
        // obtains the token). everything else, status included, needs a valid token.
        if (action == Cmd.PAIR) {
            val label = get(Extras.LABEL) ?: ""
            if (label.length > Defaults.LABEL_MAX) return failure(GENERIC_ERROR, Limits.LABEL_ERROR)
            val rec = TokenStore.redeem(permit, ctx, get(Extras.CODE) ?: "", System.currentTimeMillis(), label)
                ?: return failure(AUTH_FAILED, "invalid or expired pairing code")
            val data = JSONObject().put("token", rec.token).put("id", rec.id).put("label", rec.label).put("expires", rec.expires)
            // on the new client's own permit, as in HostService.pair.
            return Reply(OK, envelope(Commands.Result(true, data, null)), permit.forClient(ctx, rec))
        }

        val record = TokenStore.find(ctx, get(Extras.TOKEN))
            ?: return failure(AUTH_FAILED, TokenStore.refusal(ctx, get(Extras.TOKEN), Surface.INTENTS))
        // the same count as over http. how many are in progress needs no limit here: it is one
        // at a time.
        if (!Limits.allowClient(record.id)) return failure(GENERIC_ERROR, Limits.RATE_ERROR)

        val client = permit.forClient(ctx, record)
        val promptBy = arrived + Defaults.PROMPT_TIMEOUT_INTENTS_MS
        val result = Commands.runGuarded(ctx, action, get, record, promptBy, client, endBy)
        return Reply(if (result.ok) OK else GENERIC_ERROR, envelope(result), client)
    }

    private fun envelope(r: Commands.Result): String =
        Base64.encodeToString(r.toJson().toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

    companion object {
        private const val OK = 0
        private const val GENERIC_ERROR = 1
        private const val AUTH_FAILED = 2

        // commands serialize through one worker so a blocking gesture cannot
        // overlap the next command. any app can send broadcasts, so the line has an end.
        private val EXECUTOR = ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(Defaults.INTENTS_MAX_QUEUED),
        )
    }
}
