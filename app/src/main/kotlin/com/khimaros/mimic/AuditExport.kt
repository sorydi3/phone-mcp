package com.khimaros.mimic

import android.content.Context
import java.io.OutputStream
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

// writes copies of the audit log to where the user wants them. that may be in another app or on
// a network, and may take forever: android has no way to give up on it. so it has threads of its
// own, and neither the log nor the saving of changes waits for them.
//
// each export has a copy of the whole log in memory until it ends. so there are at most
// MAX_EXPORTS, and no line for more: one too many is refused before anything is copied. if that
// many hang, there is no other export until one of them ends, or the app does.
object AuditExport {
    // more than one, so that one that hangs does not keep the next from working.
    const val MAX_EXPORTS = 2

    // a SynchronousQueue holds nothing: a task gets a thread at once, or is rejected.
    private val threads = ThreadPoolExecutor(0, MAX_EXPORTS, 10L, TimeUnit.SECONDS, SynchronousQueue<Runnable>())

    // whether one more would be refused now. only start can tell for sure.
    fun busy(): Boolean = threads.activeCount >= MAX_EXPORTS

    // begin an export, on any thread, without waiting. false if there are too many: then nothing
    // was done, and nothing will be. open is asked for the file once there is a copy. done hears,
    // on the export's thread, whether all of it was written.
    fun start(ctx: Context, open: () -> OutputStream?, done: (Boolean) -> Unit): Boolean = try {
        threads.execute {
            val written = try {
                val log = AuditLog.export(ctx)
                checkNotNull(open()) { "could not open the file" }.use { it.write(log) }
                true
            } catch (_: Exception) {
                false
            }
            done(written)
        }
        true
    } catch (_: RejectedExecutionException) {
        false
    }
}
