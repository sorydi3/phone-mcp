package com.khimaros.mimic

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import java.util.concurrent.Executors

// All mutations and final admission share Access. The private, non-backed-up
// snapshot is necessary but never sufficient: process death loses the witness.
internal object Sessions {
    private val state = SessionState()
    private var current: Receipt? = null
    // Concurrent first requests from one client must converge on the same receipt.
    private val pendingByClient = mutableMapOf<String, Receipt>()
    private var idleSince = 0L
    private var last: Receipt? = null
    private var prefs: SharedPreferences? = null
    private val writer = Executors.newSingleThreadExecutor()
    private fun now() = System.currentTimeMillis()
    private fun tick() = SystemClock.elapsedRealtime()

    fun connect(ctx: Context) {
        val store = ctx.getSharedPreferences("session", Context.MODE_PRIVATE)
        store.edit().clear().apply()
        Access.exclusive { prefs = store; invalidate() }
    }

    private fun forget() {
        state.grant = null
        prefs?.edit()?.clear()?.apply()
    }

    fun invalidate() {
        check(Access.held())
        state.invalidate()
        prefs?.edit()?.clear()?.apply()
        pendingByClient.clear()
        MimicService.instance?.refreshControls()
    }

    // Re-check long commands at each screen access, including each scroll step.
    private val guard = ThreadLocal<() -> Boolean>()
    private val expected = ThreadLocal<NodeTree.Control?>()
    fun expect(control: NodeTree.Control?) { expected.set(control) }
    fun verify(node: android.view.accessibility.AccessibilityNodeInfo, target: android.view.accessibility.AccessibilityNodeInfo = node) {
        if (executing() && expected.get() != NodeTree.control(node, target))
            throw Blocklist.Refused(Blocklist.CHANGED_ERROR)
    }

    fun <T> guarded(check: () -> Boolean, work: () -> T): T {
        guard.set(check)
        return try { work() } finally { guard.remove(); expected.remove() }
    }

    fun executing() = guard.get() != null

    fun checkExecution() {
        if (guard.get()?.invoke() == false) throw Blocklist.Refused(Blocklist.PAUSED_ERROR)
    }

    fun owns(receipt: Receipt) = current === receipt
    fun idleRemaining() = Access.exclusive { (idleSince + SessionPolicy.TTL - tick()).coerceAtLeast(1L) }
    fun active() = Access.exclusive { current != null }
    fun previousApp() = Access.exclusive { (current ?: last)?.previousApp }

    fun epoch() = state.epoch
    fun paused() = state.paused
    fun home() = Access.exclusive {
        current?.let {
            val scope = grant()
            val remaining = scope?.remaining(now(), tick())
            val status = if (state.paused) "Paused" else "Active"
            val access = if (remaining == null) "Ask each time" else
                "${(remaining + 59999) / 60000} min left · Read screen text, scroll vertically and go back"
            val data = if (scope == null) "No ongoing screen access" else "Screen text shared · Screenshots off"
            it.client to "$status · ${it.name} (${it.client})\n${scope?.app ?: it.app}\n$access\n$data\nLast action · ${SessionPolicy.actionName(it.lastAction)}"
        }
    }

    fun summary() = Access.exclusive {
        listOfNotNull(current, last).joinToString("\n\n") { it.summary() }.ifEmpty { "No requests this run." }
    }

    private fun finish() {
        current?.let { it.end = now(); last = it; AuditChanges.changed() }
        current = null
        forget()
    }

    fun revoked(id: String) {
        check(Access.held())
        if (current?.client == id) {
            finish()
            state.stop()
            MimicService.instance?.refreshControls()
        }
    }

    fun kill() {
        check(Access.held())
        finish()
        pendingByClient.clear()
        state.kill()
    }

    fun pause() = Access.exclusive {
        if (current != null && !state.paused) {
            state.pause()
            AuditChanges.changed()
            KeepAwake.clear("paused")
            MimicService.instance?.refreshControls()
        }
    }

    fun resume(front: String) = Access.exclusive {
        if (state.paused && front.isNotBlank() && KeepAwake.interactive()) {
            grant() // Drop invalid snapshots and clock failures even when returning to the same app.
            state.resume(front, now(), tick())
            AuditChanges.changed()
            if (state.grant == null) forget()
            MimicService.instance?.refreshControls()
        }
    }

    fun stop(ctx: Context, id: String) {
        val save = Access.exclusive {
            if (current?.client == id) {
                finish()
                state.stop()
                KeepAwake.clear("stopped")
            }
            Permissions.beginStop(ctx.applicationContext, id)
        }
        writer.execute {
            try { save() } catch (_: Storage.NotSaved) { MimicService.instance?.tellNotSaved() }
        }
    }

    // Pending requests have no authority over the displayed receipt.
    fun pending(id: String, name: String): Receipt {
        check(Access.held())
        return current?.takeIf { it.client == id } ?: pendingByClient.getOrPut(id) { Receipt(id, now(), name) }
    }

    fun admit(receipt: Receipt, app: String, cls: String, action: String, readsScreen: Boolean) {
        check(Access.held())
        if (current !== receipt) {
            if (receipt.end != null || pendingByClient.remove(receipt.client) !== receipt) throw Access.Revoked()
            finish()
            current = receipt
        }
        idleSince = tick()
        receipt.record(app, cls, action, readsScreen)
        AuditChanges.changed()
    }

    fun grant(): SessionGrant? {
        check(Access.held())
        val grant = state.grant ?: return null
        if (grant.remaining(now(), tick()) == 0L || WallClock.behind(now()) ||
            prefs?.getString("scope", null) != grant.snapshot()) {
            forget()
            return null
        }
        return grant
    }

    // Serialize writes with the prompt turn. Publish only after a successful
    // synchronous write off-lock, then recheck the original permit and epoch.
    fun save(grant: SessionGrant, receipt: Receipt, epoch: Any, stands: () -> Boolean) {
        val store = Access.exclusive {
            if (state.epoch !== epoch || current !== receipt || state.paused || !stands()) null
            else {
                forget()
                prefs
            }
        } ?: return
        val saved = try {
            store.edit().putString("scope", grant.snapshot()).commit()
        } catch (_: RuntimeException) { false }
        Access.exclusive {
            if (saved && state.epoch === epoch && current === receipt && stands() &&
                !state.paused && grant.remaining(now(), tick()) > 0) state.grant = grant
            else forget()
        }
        if (!saved) MimicService.instance?.tellNotSaved()
    }

    data class Badge(val client: String, val name: String, val app: String, val action: String, val paused: Boolean, val seconds: Long?)

    fun badge(front: String?, unlocked: Boolean, prompting: Boolean) = Access.exclusive {
        val active = state.grant != null
        val grant = grant()
        if (current != null && !state.paused && grant == null && (active || tick() - idleSince >= SessionPolicy.TTL)) finish()
        current?.let {
            if (!unlocked || (!prompting && grant != null && front != grant.app)) pause()
            Badge(it.client, it.name, grant?.app ?: it.app, SessionPolicy.actionName(it.lastAction), state.paused,
                grant?.let { g -> (g.remaining(now(), tick()) + 999) / 1000 })
        }
    }
}
