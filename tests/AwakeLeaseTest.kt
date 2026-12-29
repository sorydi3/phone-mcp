package com.khimaros.mimic

// Protocol.kt normally gets these from the Android build.
object BuildConfig {
    const val APPLICATION_ID = "fixture"
    const val VERSION_NAME = "fixture"
}

fun main() {
    for (cmd in listOf(Cmd.STATUS, Cmd.DUMP, Cmd.FIND, Cmd.WAIT, Cmd.PACKAGES, Cmd.SCREENSHOT))
        check(!AwakeLease.interactive(ActionClass.of(cmd)))
    for (cmd in listOf(Cmd.TAP, Cmd.CLICK, Cmd.LONG_PRESS, Cmd.SWIPE, Cmd.SCROLL, Cmd.SET_TEXT, Cmd.GLOBAL, Cmd.LAUNCH))
        check(AwakeLease.interactive(ActionClass.of(cmd)))

    val order = AwakeLease<Int>()
    order.battery(0, false)
    for ((i, owner) in listOf("a", "b", "a").withIndex()) {
        val time = i * 2L
        val ticket = checkNotNull(order.begin(time, owner, i, null, null, Cmd.TAP))
        order.finish(time + 1, ticket, true)
        check(order.badge() == "$owner" + (if (i == 0) "" else " +1") + " · Active")
    }

    val restored = AwakeLease<Int>(capped = true)
    restored.battery(0, false)
    check(restored.begin(1, "a", 1, null, null, Cmd.TAP) == null)
    check(restored.begin(2, "a", 1, null, restored.barrier, Cmd.TAP) != null)
    val lease = AwakeLease<Int>()
    fun tap(t: Long, approval: Any? = null) = lease.begin(t, "a", 1, null, approval, Cmd.TAP)
    check(tap(0) == null)
    lease.battery(0, false)
    val prompt = checkNotNull(lease.begin(1, "a", 1, 100, null, Cmd.TAP))
    check(lease.badge() == "a · Waiting for approval")
    lease.finish(2, prompt, false)
    check(lease.badge() == null)
    val first = checkNotNull(tap(3))
    val other = checkNotNull(lease.begin(4, "3fa91c123", 2, null, null, Cmd.LAUNCH))
    check(lease.badge() == "3fa91c +1 · Allowed · launch")
    lease.drop(5) { it == 2 }
    lease.finish(6, other, true)
    check(lease.until("3fa91c123") == null && lease.badge() == "a · Allowed · tap")
    val second = checkNotNull(tap(7))
    lease.finish(8, first, true)
    check(lease.badge() == "a · Allowed · tap")
    lease.finish(9, second, true)
    check(lease.badge() == "a · Active" && lease.next() == 90_009L)
    lease.expire(90_009)
    check(!lease.active())

    val running = checkNotNull(tap(100_000))
    lease.battery(100_001, true)
    check(lease.active() && tap(100_002) == null)
    lease.finish(100_003, running, true)
    check(!lease.active())
    lease.battery(100_004, false)
    val stale = checkNotNull(tap(100_005))
    lease.drop(100_006) { true } // kill or disconnect
    lease.finish(100_007, stale, true)
    check(!lease.active())
    val deadline = lease.cap
    for (t in 100_008L until deadline step 50_000L) {
        lease.finish(t, checkNotNull(tap(t)), true)
        check(lease.cap == deadline)
    }
    lease.expire(deadline)
    val barrier = checkNotNull(lease.barrier)
    check(!lease.active() && tap(deadline) == null && tap(deadline, Any()) == null)
    check(lease.begin(deadline, "a", 1, deadline + 100, null, Cmd.TAP) == null)
    check(tap(deadline + 1, barrier) != null)
    check(lease.cap == deadline + 1 + AwakeLease.MAX)
    lease.expire(lease.cap)
    check(tap(lease.cap, barrier) == null)
}
