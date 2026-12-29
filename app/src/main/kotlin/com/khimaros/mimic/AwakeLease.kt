package com.khimaros.mimic

// Serialized by Access. All times are elapsedRealtime milliseconds.
internal class AwakeLease<P>(capped: Boolean = false) {
    companion object {
        const val GRACE = 90_000L
        const val MAX = 900_000L

        fun interactive(cls: String?) = cls == ActionClass.INTERACT ||
            cls == ActionClass.TYPE || cls == ActionClass.LAUNCH
    }

    class Ticket<P>(val owner: String, val permit: P, val prompt: Boolean, var until: Long, val action: String)
    private val tickets = mutableSetOf<Ticket<P>>()
    private val grace = mutableMapOf<String, Ticket<P>>()
    private var idleSince = 0L
    var cap = 0L
        private set
    var barrier: Any? = if (capped) Any() else null
        private set
    var low = true
        private set

    fun active() = tickets.isNotEmpty() || grace.isNotEmpty()
    fun badge(): String? {
        val prompt = tickets.lastOrNull { it.prompt }
        val ticket = prompt ?: tickets.lastOrNull() ?: grace.values.lastOrNull() ?: return null
        val others = (tickets.map { it.owner } + grace.keys).toSet().size - 1
        val clients = ticket.owner.take(6) + if (others > 0) " +$others" else ""
        val state = when {
            prompt != null -> "Waiting for approval"
            tickets.isNotEmpty() -> "Allowed · " + ticket.action.lowercase()
            else -> "Active"
        }
        return "$clients · $state"
    }

    fun next() = (tickets + grace.values).minOfOrNull { it.until }
    fun until(id: String) = (tickets + grace.values).filter { it.owner == id }.maxOfOrNull { it.until }

    fun expire(now: Long) {
        if (!active()) return
        val last = (tickets + grace.values).maxOf { it.until }
        if (now >= cap && last == cap) barrier = Any()
        tickets.removeAll { it.until <= now }
        grace.values.removeAll { it.until <= now }
        if (!active()) idleSince = last
    }

    fun begin(now: Long, owner: String, permit: P, promptUntil: Long?, approval: Any?, action: String): Ticket<P>? {
        expire(now)
        if (low || (promptUntil != null && promptUntil <= now)) return null
        if (barrier != null) {
            if (promptUntil != null || approval !== barrier) return null
            barrier = null
            cap = 0
        }
        // Short gaps (including prompt dismissal and failed commands) cannot roll the cap.
        if (!active() && (cap == 0L || now - idleSince >= GRACE)) cap = now + MAX
        if (now >= cap) {
            barrier = Any()
            return null
        }
        return Ticket(owner, permit, promptUntil != null, minOf(promptUntil ?: cap, cap), action).also { tickets.add(it) }
    }

    fun finish(now: Long, ticket: Ticket<P>, success: Boolean) {
        expire(now)
        if (!tickets.remove(ticket)) return
        if (success && !ticket.prompt && !low) {
            ticket.until = minOf(now + GRACE, cap)
            grace.remove(ticket.owner) // Move the renewed client to the end of insertion order.
            grace[ticket.owner] = ticket
        }
        if (!active()) idleSince = now
    }

    fun drop(now: Long, invalid: (P) -> Boolean): Boolean {
        expire(now)
        val was = active()
        val removed = tickets.removeAll { invalid(it.permit) }
        val removedGrace = grace.values.removeAll { invalid(it.permit) }
        if (was && !active()) idleSince = now
        return removed || removedGrace
    }

    fun battery(now: Long, restricted: Boolean) {
        expire(now)
        low = restricted
        if (low) {
            val was = active()
            grace.clear()
            tickets.removeAll { it.prompt }
            if (was && !active()) idleSince = now
        }
    }
}
