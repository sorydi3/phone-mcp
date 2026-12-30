package com.khimaros.mimic

import java.util.concurrent.CopyOnWriteArraySet

// Writers may hold Access's lock. Only enqueue work here, never read UI or session state.
internal object AuditChanges {
    val observers = CopyOnWriteArraySet<AuditRefresh>()
    fun changed() = observers.forEach { it.request() }
}

// One per visible interval. A burst schedules one read, and changes during that
// read need just one follow-up. Don't postpone the deadline on continuous traffic.
internal class AuditRefresh(private val schedule: () -> Unit) {
    private var closed = false
    private var queued = false
    private var reading = false
    private var dirty = false

    @Synchronized fun request() {
        if (closed || queued) return
        if (reading) {
            dirty = true
        } else {
            queued = true
            schedule()
        }
    }

    @Synchronized fun begin() {
        queued = false
        reading = true
    }

    @Synchronized fun complete() {
        reading = false
        if (dirty) request()
        dirty = false
    }

    @Synchronized fun close() {
        closed = true
        AuditChanges.observers.remove(this)
    }
}
