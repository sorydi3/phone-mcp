package com.khimaros.mimic

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.Future
import java.util.concurrent.TimeoutException

// notices that the device's clock was set back. tokens end by that clock, so setting it back would
// make them last. so this keeps the latest time that it has seen, and as long as the clock is more
// than Defaults.CLOCK_BACK_MS behind that, no token works (see TokenStore.Record.valid).
//
// A process restart replays elapsedRealtime from the durable sample on this boot.
// Across boots we charge the entire interval we allowed before requiring another
// synced sample. A short-lived process cannot repeatedly discard that interval.
//
// the file is not in access.json: that would have to be written, encrypted, and pinned each half hour.
// neither needs the other: whenever the app dies, this one is there as a whole, as it was at some
// earlier time. like the anchor it does not protect from who can write the app's private data.
//
// if the clock was wrong before, and far ahead, it is behind once it is set right, maybe for years.
// only the user can tell, and they are asked just that, at the device: see TokenStore.beginTrustClock
// for what becomes of the tokens then, and accept. nothing else has the clock count again.
//
// anyone may ask, also with Access's lock held: only load and ensureCoverage wait for disk, on workers without Access.
object WallClock {
    // in the data directory, like the anchor.
    internal const val NAME = "clock.seen"
    private const val HEADER = "clock seen 2"
    private const val COVERAGE = 2 * Defaults.CLOCK_SAVE_MS
    private var boot = -1
    private var coveredUntil = 0L
    private var checkpoint: Future<*>? = null
    private var retry: Future<*>? = null
    // Written and read under Access, including by the periodic check.
    private var rolledBack = false
    const val RETRY_ERROR = "clock checkpoint unavailable; retry shortly"

    // the time that is taken for the last one seen if the file is damaged or cannot be read: any
    // clock is behind it, until the user says otherwise. halved, so that it can go on.
    private const val UNKNOWN = Long.MAX_VALUE / 2

    // the latest time seen, and what SystemClock.elapsedRealtime said then.
    private class Mark(val wall: Long, val elapsed: Long)

    // held only for a moment, and nothing else is taken with it.
    private val lock = Any()

    // null until loaded.
    private var mark: Mark? = null

    // how often the user has said that the clock is right (see accept).
    private var era = 0

    // when the time seen has got here, it is saved again.
    private var due = 0L
    private var file: StateFile? = null

    // the only thread that writes after load.
    private val writer = ScheduledThreadPoolExecutor(
        1, ThreadFactory { task -> Thread(task, "clock").apply { isDaemon = true } },
    )

    // for Storage, once, before any client is in force.
    fun load(ctx: Context) {
        Storage.requireWorker()
        val own = StateFile(ctx.applicationContext.dataDir, NAME)
        val elapsed = SystemClock.elapsedRealtime()
        val now = System.currentTimeMillis()
        val initial = try {
            boot = Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT)
            check(boot >= 0)
            val found = own.read()?.let { decode(it, boot, elapsed) } ?: now
            Mark(maxOf(now, found), elapsed)
        } catch (_: Exception) { Mark(UNKNOWN, elapsed) }
        synchronized(lock) {
            file = own
            mark = initial
        }
        // Establish coverage before Storage publishes any clients, even on first use.
        if (initial.wall != UNKNOWN) save()
        writer.scheduleWithFixedDelay(
            { behind(System.currentTimeMillis()) }, Defaults.CLOCK_SAVE_MS, Defaults.CLOCK_SAVE_MS, TimeUnit.MILLISECONDS,
        )
    }

    // whether the clock, which says now, was set back too far for any token to count. nobody knows
    // before load, so then it was.
    //
    // the time seen is also saved while the clock is behind. if it was not, a restart would go back to
    // what was seen before the clock was set back, and the clock may have caught up with that by then.
    fun behind(now: Long): Boolean = Access.exclusive {
        val blocked = observe(now)
        if (rolledBack) TokenStore.cancelPairing("clock")
        blocked
    }

    private fun observe(now: Long): Boolean = synchronized(lock) {
        val elapsed = SystemClock.elapsedRealtime()
        val seen = mark?.let { goneOn(it, elapsed) }
        if (seen == null) {
            true
        } else {
            if (now > seen) mark = Mark(now, elapsed)
            val latest = maxOf(now, seen)
            if (latest >= due && latest < UNKNOWN) saveSoon(latest)
            rolledBack = now < seen - Defaults.CLOCK_BACK_MS
            rolledBack || latest > coveredUntil
        }
    }

    // the era now. what was begun in one does not count in a later one: the ends that it goes by are
    // those of a clock that the user has said was wrong.
    fun era(): Int = synchronized(lock) { era }

    fun isCurrent(of: Int): Boolean = synchronized(lock) { era == of }

    // for a change that goes by the clock: null while that is behind.
    fun eraIfRight(now: Long): Int? = Access.exclusive { if (behind(now)) null else era() }

    fun needsCheckpoint(): Boolean = Access.exclusive {
        behind(System.currentTimeMillis()) && !rolledBack
    }

    // Share an outstanding write across workers, and never wait inside either lock.
    fun ensureCoverage(ctx: Context): Boolean {
        Storage.requireWorker()
        Storage.load(ctx)
        if (!needsCheckpoint()) return true
        val task = synchronized(lock) {
            checkpoint?.takeUnless { it.isDone } ?: requestSave()
        }
        try {
            task.get(1500, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            return false
        } catch (_: java.util.concurrent.ExecutionException) {
            return false
        }
        return !needsCheckpoint()
    }

    // for the user's word that the clock is right: null if it is not behind.
    fun eraIfBehind(now: Long): Int? = Access.exclusive {
        behind(now)
        if (boot >= 0 && rolledBack) era() else null
    }

    // the user has said that the clock is right although it is behind (see TokenStore.beginTrustClock,
    // the only way here): go on from `at`, which it said then. call only once every token has ended,
    // also after a power loss, and before any other change is saved. if the app dies before this is
    // saved, the clock is behind again, and the user has to say it again.
    fun accept(of: Int, at: Long) {
        synchronized(lock) {
            if (era == of) {
                era++
                mark = Mark(at, SystemClock.elapsedRealtime())
                // The old durable mark is stricter until the writer replaces it.
                coveredUntil = at + COVERAGE
                saveSoon(at)
            }
        }
    }

    // what the clock should say by now, if it said mark.wall then. no more than UNKNOWN, which is the
    // most that decode takes.
    private fun goneOn(from: Mark, elapsed: Long): Long = minOf(UNKNOWN, from.wall + (elapsed - from.elapsed))

    private fun requestSave(): Future<*> = writer.submit { save() }.also { checkpoint = it }

    // Call with the clock lock held.
    private fun saveSoon(latest: Long) {
        due = latest + Defaults.CLOCK_SAVE_MS
        requestSave()
    }

    // Once during load, then only on the writer. Never extend coverage on failure.
    private fun save() {
        val own = file ?: return
        val (sample, version) = synchronized(lock) {
            val elapsed = SystemClock.elapsedRealtime()
            val seen = goneOn(mark ?: return, elapsed)
            due = seen + Defaults.CLOCK_SAVE_MS
            Pair(Mark(seen, elapsed), era)
        }
        try {
            check(boot >= 0)
            own.prepare(encode(sample.wall, sample.elapsed))
            own.land()
            own.sync()
            synchronized(lock) {
                if (era == version) {
                    coveredUntil = sample.wall + COVERAGE
                    retry?.cancel(false)
                    retry = null
                }
            }
        } catch (_: Exception) {
            // Many workers may have tried while storage was unavailable.
            // Keep at most one delayed retry, even during sustained traffic.
            synchronized(lock) {
                if (era != version || retry != null) return
                retry = writer.schedule(Runnable {
                    synchronized(lock) {
                        retry = null
                        if (era == version && checkpoint?.isDone != false) requestSave()
                    }
                }, 30, TimeUnit.SECONDS)
            }
        }
    }

    internal fun encode(seen: Long, elapsed: Long = SystemClock.elapsedRealtime()): ByteArray =
        "$HEADER\n$seen\n$boot\n$elapsed\n".toByteArray(Charsets.UTF_8)

    internal fun decode(content: ByteArray, currentBoot: Int, elapsed: Long): Long {
        val lines = String(content, Charsets.UTF_8).split("\n")
        val wall = lines[1].toLong().also { check(it in 0..UNKNOWN) }
        if (lines.size == 3 && lines[0] == "clock seen 1" && lines.last().isEmpty()) {
            return minOf(UNKNOWN, wall + COVERAGE)
        }
        check(lines.size == 5 && lines[0] == HEADER && lines.last().isEmpty())
        val previousBoot = lines[2].toInt().also { check(it in 0..currentBoot) }
        val saved = lines[3].toLong().also { check(it in 0..UNKNOWN) }
        if (previousBoot != currentBoot) return minOf(UNKNOWN, wall + COVERAGE + elapsed)
        check(elapsed >= saved)
        return goneOn(Mark(wall, saved), elapsed)
    }
}
