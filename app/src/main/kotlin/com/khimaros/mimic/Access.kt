package com.khimaros.mimic

import android.content.Context
import java.io.IOException

enum class Surface { INTENTS, HTTP, MCP }

// the one authorization boundary between requests and whatever can revoke them. a
// request may lose its right to act at any moment: its listener is retired, its
// surface is switched off, or its client is revoked. checking first and acting after
// leaves a gap for that, so both sides take the same lock: Permit.commit runs a short
// state change (redeem a code, remember an answer, admit a command or a response)
// with the check, and revocation waits for it or comes first. nothing that blocks
// belongs under the lock, since the main thread takes it: waits for the user go
// through Permit.await, which revocation interrupts, responses are sent through
// Permit.deliver, which revocation cancels, the interfaces are read before it is
// taken, and changes are saved to disk without it, but for the rename at the end, which
// is short (see Storage).
object Access {
    private val lock = Any()

    // bumped on every change of a surface, so off and on again is not the same as
    // never off: a request from before does not come back to life.
    private val epochs = IntArray(Surface.values().size)

    // threads inside Permit.await.
    private val waiting = HashMap<Thread, Permit>()

    // responses admitted by Permit.deliver and not yet sent.
    private class Delivery(val permit: Permit, val cancel: () -> Unit)
    private val delivering = HashSet<Delivery>()

    // thrown to abandon a request that may no longer act. an IOException, since over
    // http it is handled as a lost connection is: with no answer.
    class Revoked : IOException("revoked: the client, surface, or address this request used was turned off")

    fun <T> exclusive(block: () -> T): T = synchronized(lock) { block() }

    // whether this thread has the lock.
    fun held(): Boolean = Thread.holdsLock(lock)

    // run a state change that may revoke requests. those that it does revoke are
    // stopped before this returns: a wait is interrupted, and an admitted response is
    // cancelled. cancelling is transport work, so it is done after the lock is let go.
    fun <T> revoking(block: () -> T): T {
        val cancelled = ArrayList<Delivery>()
        val result = exclusive {
            block().also {
                KeepAwake.revoked()
                for ((thread, permit) in waiting) if (!permit.valid()) thread.interrupt()
                delivering.filterTo(cancelled) { !it.permit.valid() }
            }
        }
        for (delivery in cancelled) delivery.cancel()
        return result
    }

    // Pending grants belong to one policy snapshot. Identity prevents an ABA
    // change (including a renewal to the same expiry) from reviving an answer.
    private var trust = Any()

    internal fun trustChanged() {
        check(held())
        trust = Any()
        Sessions.invalidate()
    }

    // run a surface's state change; block says whether anything changed.
    fun switch(surface: Surface, block: () -> Boolean) = revoking {
        if (block()) {
            epochs[surface.ordinal]++
            Sessions.invalidate()
            TokenStore.cancelPairing()
        }
    }

    // the lifetime of one listener. once retired, for good.
    class Generation {
        private var retired = false

        fun isRetired(): Boolean = exclusive { retired }

        // do not call with the lock held: see revoking.
        fun retire() = revoking {
            if (!retired) TokenStore.cancelPairing()
            retired = true
        }
    }

    // a request's arrival, before it is known which surface it is for. created as soon
    // as the request (or its connection) comes in, so time spent queued counts.
    // reachable is asked outside the lock: is the address it came in on still allowed.
    class Arrival(private val generation: Generation = Generation(), private val reachable: () -> Boolean = { true }) {
        private val snapshot = exclusive { Triple(epochs.clone(), trust, Sessions.epoch()) }
        private val seen = snapshot.first
        private val session = snapshot.third
        fun sessionCurrent() = session === Sessions.epoch()

        internal fun samePolicy(): Boolean = snapshot.second === trust

        // throws Revoked if the listener is gone. it says nothing about a surface.
        fun check() = guarded { }

        // the right to act for any of the surfaces, or null if they are all off.
        fun permit(ctx: Context, vararg surfaces: Surface): Permit? = exclusive {
            surfaces.filter { AppState.enabled(ctx, it) }.ifEmpty { null }?.let { Permit(this, it) }
        }

        internal fun unchanged(surface: Surface): Boolean = epochs[surface.ordinal] == seen[surface.ordinal]

        internal fun retired(): Boolean = generation.isRetired()

        internal fun <T> guarded(block: () -> T): T {
            if (!reachable()) throw Revoked()
            // checked last, under the lock: reading the interfaces takes a while, and
            // the listener may have been retired meanwhile.
            return exclusive {
                if (retired()) throw Revoked()
                block()
            }
        }
    }

    // valid while the listener lives and one of the surfaces, on when this was made,
    // has not been switched since the request arrived; for a client's permit, also only
    // while that client has not been revoked.
    class Permit internal constructor(
        private val arrival: Arrival,
        private val surfaces: List<Surface>,
        private val client: () -> Boolean = { true },
    ) {
        // call with the lock held.
        internal fun valid(): Boolean = !arrival.retired() && surfaces.any { arrival.unchanged(it) } && client()

        // the same right, held for one client. everything done for a token holder goes
        // through one of these: matching the token proves nothing a moment later. it also ends
        // when the token expires, by the end that record has: record is as it was when the request
        // came in, so renewing the token does not make this last longer, or bring it back. nothing
        // interrupts a wait then, but no commit gets through.
        fun forClient(ctx: Context, record: TokenStore.Record): Permit =
            Permit(arrival, surfaces, TokenStore.standing(ctx, record))

        // Storage checks the original arrival under the same lock as surface
        // switches, listener retirement, policy changes and the final rename.
        fun approvalStanding(): () -> Boolean = { arrival.samePolicy() && valid() }

        // which surfaces it is for, for the audit log.
        fun via(): String = surfaces.joinToString("+") { it.name.lowercase() }

        // run block if the request may still act, else throw Revoked without running
        // it. a revocation cannot fall between the check and the end of block, so keep
        // it short, and never block in it.
        fun <T> commit(block: () -> T): T = arrival.guarded {
            if (!valid()) throw Revoked()
            block()
        }

        internal fun sessionCurrent() = arrival.sessionCurrent()

        fun check() = commit { }

        // run a blocking wait, without the lock. revocation interrupts it. its outcome
        // proves nothing by itself: act on it only through commit.
        fun <T> await(block: () -> T): T {
            val thread = Thread.currentThread()
            commit { waiting[thread] = this }
            try {
                return block()
            } catch (e: InterruptedException) {
                check()
                throw e
            } finally {
                exclusive { waiting.remove(thread) }
            }
        }

        // send a response that is already serialized. the commit here is the response-
        // admission point: revoked before it, the request throws Revoked and send never
        // runs. send runs without the lock, since it blocks. a revocation meanwhile
        // calls cancel, on its own thread, before it returns; cancel must not block, and
        // should make send fail. bytes send has already handed to the transport cannot
        // be recalled.
        private var responseAllowed: (() -> Boolean)? = null

        internal fun guardResponse(check: () -> Boolean) = commit {
            val earlier = responseAllowed
            responseAllowed = { earlier?.invoke() != false && check() }
        }

        fun deliver(cancel: () -> Unit, send: () -> Unit) {
            val delivery = Delivery(this, cancel)
            commit {
                if (responseAllowed?.invoke() == false) throw Revoked()
                delivering.add(delivery)
            }
            try {
                send()
            } finally {
                exclusive { delivering.remove(delivery) }
            }
        }
    }
}
