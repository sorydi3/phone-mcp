package com.khimaros.mimic

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import org.json.JSONObject

// Access serializes ownership. Window operations always run outside it on main.
internal object KeepAwake {
    private const val CHANNEL = "interactive"
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var reportedLow = false
    private var screenOn = false
    private var showing = false
    var onWindowChanged: (() -> Unit)? = null
    @Volatile var windowFailed = false
        private set(value) {
            if (field == value) return
            field = value
            main.post { onWindowChanged?.invoke() }
        }
    private val routine = mutableMapOf<String, Int>()
    private var scheduled = false
    private val draw = Runnable { render() }
    @Volatile private var keyguard: KeyguardManager? = null

    // Sample Android outside Access, then check screen broadcasts under the lock.
    fun interactive() = screenOn && service != null
    fun unlocked() = keyguard?.isKeyguardLocked == false
    private lateinit var app: Context
    private lateinit var lease: AwakeLease<Access.Permit>
    private var service: MimicService? = null
    private var enabled = false
    private fun now() = SystemClock.elapsedRealtime()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            Access.exclusive {
                if (intent.action == Intent.ACTION_SCREEN_OFF) {
                    screenOn = false
                    Sessions.pause()
                    service?.refreshControls()
                    clear("screen_off")
                } else if (intent.action == Intent.ACTION_SCREEN_ON || intent.action == Intent.ACTION_USER_PRESENT) {
                    screenOn = true
                    service?.refreshControls()
                } else {
                    val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                    val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                    val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                        status == BatteryManager.BATTERY_STATUS_FULL
                    val low = !charging && (level < 0 || scale <= 0 || level * 100 <= scale * 15)
                    if (low != lease.low) change("low_battery") {
                        reportedLow = low && lease.active()
                        if (reportedLow) event("low_battery")
                        lease.battery(it, low)
                    }
                }
            }
        }
    }

    fun connect(s: MimicService) {
        service?.takeIf { it !== s }?.let { disconnect(it) }
        val ctx = s.applicationContext
        val prefs = ctx.getSharedPreferences(CHANNEL, Context.MODE_PRIVATE)
        keyguard = ctx.getSystemService(KeyguardManager::class.java)
        val interactive = ctx.getSystemService(PowerManager::class.java)?.isInteractive == true
        val capped = prefs.getBoolean("capped", false)
        val first = Access.exclusive {
            val init = !::lease.isInitialized
            if (init) {
                app = ctx
                lease = AwakeLease(capped)
            }
            screenOn = interactive
            service = s
            enabled = AppState.keepAwake(ctx)
            init
        }
        if (first) {
            val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED).apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else ctx.registerReceiver(receiver, filter)
        }
    }

    fun disconnect(s: MimicService) {
        s.hideBadge()
        Access.exclusive {
            if (service === s) {
                service = null
                clear("disconnect")
                showing = false
            }
        }
    }

    fun windowLost(s: MimicService) = Access.exclusive {
        if (service === s) {
            showing = false
            if (!windowFailed) event("window_failed")
            windowFailed = true
            clear("window_failed")
        }
    }

    fun windowAttached(s: MimicService, id: Int) = Access.exclusive {
        if (service === s && id >= 0) windowFailed = false
    }

    fun refresh() = Access.exclusive {
        if (::lease.isInitialized && lease.active()) change("prompt") {}
    }

    fun setting(on: Boolean) {
        enabled = on
        if (!on) clear("disabled")
    }

    fun clear(reason: String) {
        if (::lease.isInitialized && lease.active()) change(reason) {
            if (lease.drop(it) { true } && reason == "kill") event("stop_kill")
        }
    }

    fun revoked() {
        if (::lease.isInitialized && lease.active()) change("revoked") {
            if (lease.drop(it) { p -> !p.valid() }) event("stop_revoked")
        }
    }

    fun barrier(cls: String, unlocked: Boolean): Any? = Access.exclusive {
        if (!unlocked || !screenOn || !enabled || service == null || !AwakeLease.interactive(cls) || lease.low) null
        else {
            if (lease.active() && now() >= lease.cap) change("cap") {}
            lease.barrier
        }
    }

    fun begin(id: String, permit: Access.Permit, cls: String, action: String, approval: Any? = null,
              promptBy: Long? = null, unlocked: Boolean = unlocked()): AwakeLease.Ticket<Access.Permit>? = Access.exclusive {
        if (!unlocked || !screenOn || !enabled || service == null || !AwakeLease.interactive(cls) || !permit.valid()) null
        else if (lease.low) {
            if (!reportedLow) event("low_battery")
            reportedLow = true
            null
        } else {
            var ticket: AwakeLease.Ticket<Access.Permit>? = null
            change("start") { time ->
                val deadline = promptBy?.let { time + (it - SystemClock.uptimeMillis()) }
                ticket = lease.begin(time, id, permit, deadline, approval, action)
            }
            ticket
        }
    }

    fun finish(ticket: AwakeLease.Ticket<Access.Permit>?, success: Boolean) {
        if (ticket != null) Access.exclusive {
            change(if (lease.low) "battery" else "finished") { lease.finish(it, ticket, success && ticket.permit.valid()) }
        }
    }

    fun status(id: String, unlocked: Boolean = unlocked()) = Access.exclusive {
        val time = now()
        val until = if (showing && screenOn && unlocked) (lease.until(id) ?: 0L) else 0L
        JSONObject().put("active", until > time).put("remaining_ms", (until - time).coerceAtLeast(0))
    }

    private fun event(reason: String) {
        if (reason in setOf("start", "stop_finished", "stop_expired")) {
            if (routine.isEmpty()) main.postDelayed({
                val counts = Access.exclusive { routine.toMap().also { routine.clear() } }
                post("routine", counts)
            }, 60_000L)
            routine[reason] = (routine[reason] ?: 0) + 1
        } else main.post { post(reason) }
    }

    private fun post(reason: String, counts: Map<String, Int> = emptyMap()) {
        val fields = counts.map { it.key to it.value }.toTypedArray()
        AuditLog.post(app, "keep_awake", "event" to reason, *fields)
    }

    private val timer = Runnable { Access.exclusive { change("expired") {} } }

    private fun change(cause: String, edit: (Long) -> Unit) {
        val before = lease.barrier
        val time = now()
        val active = lease.active()
        lease.expire(time)
        edit(time)
        if (before !== lease.barrier) {
            val capped = lease.barrier != null
            if (capped) event("cap")
            main.post {
                app.getSharedPreferences(CHANNEL, Context.MODE_PRIVATE).edit().putBoolean("capped", capped).apply()
            }
        }
        if (!active && lease.active()) event("start")
        if (active && !lease.active() && cause !in setOf("kill", "revoked", "window_failed", "low_battery") &&
            lease.barrier == null) event("stop_$cause")
        main.removeCallbacks(timer)
        lease.next()?.let { main.postDelayed(timer, (it - time).coerceAtLeast(0)) }
        // Avoid flashing a window for short failed commands. Never delay removal.
        if (cause == "start" && !showing && lease.active()) {
            if (!scheduled) main.postDelayed(draw, 150L)
        } else {
            main.removeCallbacks(draw)
            main.post(draw)
        }
        scheduled = true
    }

    // Keyguard can appear without SCREEN_OFF. Repeated draws must not defer this check.
    private val checkLock = object : Runnable {
        override fun run() {
            if (!unlocked()) Access.exclusive { clear("locked") }
            main.postDelayed(this, 1_000L)
        }
    }
    private var monitoring = false

    private fun render() {
        val unlocked = unlocked()
        val (host, text) = Access.exclusive {
            scheduled = false
            if (!screenOn || !unlocked) clear("locked")
            if (lease.next()?.let { it <= now() } == true) change("expired") {}
            service to lease.badge()
        }
        if (monitoring != (text != null)) {
            monitoring = text != null
            if (monitoring) main.postDelayed(checkLock, 1_000L)
            else main.removeCallbacks(checkLock)
        }
        if (host == null) return
        val visible = if (text == null) {
            host.hideBadge()
            false
        } else host.showBadge(text)
        if (text != null && !visible) windowLost(host)
        else Access.exclusive { showing = visible && lease.active() }
    }
}
