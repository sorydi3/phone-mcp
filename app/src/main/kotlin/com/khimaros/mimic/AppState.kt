package com.khimaros.mimic

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONException

// per-surface on/off state, persisted across reboots. three independent surfaces
// expose the same MimicService core:
//   intents -- the broadcast receiver (toggled by enabling/disabling the
//              CommandReceiver component, so a stopped surface receives nothing).
//   http    -- the rest endpoint on the localhost HostService.
//   mcp     -- the mcp endpoint on the same HostService.
// http and mcp share one foreground service, which runs while either is on.
object AppState {
    private const val PREFS = "state"
    private const val KEY_INTENTS = "intents"
    private const val KEY_HTTP = "http"
    private const val KEY_MCP = "mcp"
    private const val KEY_BOOT = "start_on_boot"
    private const val KEY_BIND = "bind_address"
    private const val KEY_APPROVAL = "require_approval"
    private const val KEY_KILL = "kill_restore"   // surfaces to restore after a kill
    private const val KEY_JOURNAL = "journal"     // see record

    // the changes of switches that may not be in the audit log yet, or null until they are read.
    // used only with Access's lock.
    private var journal: List<AuditLog.Change>? = null

    // the journal in the file made no sense when it was read, and what replaces it is not known to
    // be on disk yet. used only with Access's lock.
    private var damaged = false

    // the changes that the file may still have, as in Storage. used only with Access's lock.
    private val owed = LinkedHashSet<AuditLog.Change>()

    fun intents(ctx: Context): Boolean = enabled(ctx, Surface.INTENTS)
    fun http(ctx: Context): Boolean = enabled(ctx, Surface.HTTP)
    fun mcp(ctx: Context): Boolean = enabled(ctx, Surface.MCP)

    fun enabled(ctx: Context, surface: Surface): Boolean = prefs(ctx).getBoolean(key(surface), false)

    private fun key(surface: Surface): String = when (surface) {
        Surface.INTENTS -> KEY_INTENTS
        Surface.HTTP -> KEY_HTTP
        Surface.MCP -> KEY_MCP
    }

    // every surface change goes through here, so that it also revokes the requests
    // that came in on the surface before it (see Access).
    private fun set(ctx: Context, surface: Surface, value: Boolean) = Access.switch(surface) {
        val changed = enabled(ctx, surface) != value
        if (changed) record(ctx, "surface", "surface" to surface.name.lowercase(), "on" to value) {
            putBoolean(key(surface), value)
        }
        if (changed && !value && !anySurface(ctx)) KeepAwake.clear("kill")
        changed
    }

    // change something that the audit log has to know of. the new value and a record of the
    // change are one edit, and android only ever replaces the file as a whole. so a crash leaves
    // both or neither, and the next start puts what is missing into the log (see unlogged). the
    // record goes with the first edit after it is in the log, or sooner (see forgetLogged). does
    // not wait for the disk. call with Access's lock held.
    private fun record(
        ctx: Context, kind: String, vararg fields: Pair<String, Any>, edit: SharedPreferences.Editor.() -> Unit = {},
    ) {
        check(Access.held()) { "a switch needs the access lock" }
        if (kind == "require_approval" || kind == "bind_address") Access.trustChanged()
        if (kind != "surface") TokenStore.cancelPairing()
        val made = AuditLog.change(kind, *fields)
        val open = unlogged(ctx).filterNot { it.done } + made
        val editor = prefs(ctx).edit()
        editor.edit()
        editor.putString(KEY_JOURNAL, AuditLog.encode(open).toString()).apply()
        journal = open
        owed.add(made)
        AuditLog.changed(ctx, listOf(made))
    }

    // the journal. the first time, what an earlier run of the app left in it goes to the log.
    // call with Access's lock held.
    //
    // if it makes no sense, nothing can be learned from it, now or at a later start, so the log
    // need not wait for it. but it may have had changes that the log has not, so that goes on
    // record, as a change of its own, and it is not taken for an empty one: see forgetLogged.
    private fun unlogged(ctx: Context): List<AuditLog.Change> = journal ?: run {
        val found = saved(ctx)
        damaged = found == null
        val notice = if (damaged) listOf(AuditLog.change("journal_unreadable", "journal" to "switches")) else emptyList()
        val open = found ?: notice
        journal = open
        owed.addAll(open)
        AuditLog.recover(ctx, AuditLog.Journal.SWITCHES, found ?: emptyList())
        AuditLog.changed(ctx, notice)
        open
    }

    // null if it makes no sense. only this app writes it, all at once, so that should not happen.
    // the switches still count then: app_started has them.
    private fun saved(ctx: Context): List<AuditLog.Change>? = try {
        prefs(ctx).getString(KEY_JOURNAL, null)?.let { AuditLog.decode(JSONArray(it)) } ?: emptyList()
    } catch (_: JSONException) {
        null
    } catch (_: ClassCastException) {
        null
    }

    // for Storage, when the app starts. once this returns, the log has been handed what was in the
    // journal, whoever was first to read it. does not wait for the log.
    internal fun recover(ctx: Context) {
        prefs(ctx).contains(KEY_JOURNAL)  // waits until the file is read, so that the lock need not
        Access.exclusive { unlogged(ctx) }
    }

    // for Storage.forgetLogged: take what is done out of the file, and replace a journal that made
    // no sense. if there is none, an empty one is written: android takes a file that it cannot
    // read for an empty one, and leaves it as it is until something changes. false if that failed.
    internal fun forgetLogged(ctx: Context): Boolean {
        val gone = Access.exclusive {
            val all = unlogged(ctx)
            val left = all.filterNot { it.done }
            if (left.size < all.size || damaged || !prefs(ctx).contains(KEY_JOURNAL)) {
                prefs(ctx).edit().putString(KEY_JOURNAL, AuditLog.encode(left).toString()).apply()
                journal = left
            }
            // none of these gets into a later journal: see record.
            owed.filter { it.done && it !in left }
        }
        // this changes nothing, but returns only when the edit above, or a later one, is on disk.
        if (!prefs(ctx).edit().commit()) return false
        Access.exclusive {
            owed.removeAll(gone.toSet())
            damaged = false
        }
        AuditLog.forgotten(AuditLog.Journal.SWITCHES, gone)
        return true
    }

    fun startOnBoot(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_BOOT, false)

    // the saved choice of address for the http/mcp server; loopback by default. a
    // saved address out of range (e.g. from an older version) reads back as loopback.
    // the server may be elsewhere: HostService checks the interface before and after
    // it binds (see Net.isBindAllowed), and reports where it is in boundAddress.
    fun bindAddress(ctx: Context): String = Net.candidateOrLoopback(prefs(ctx).getString(KEY_BIND, null))

    // change the bind interface and re-apply: the running server rebinds because
    // onStartCommand notices the address differs. an address out of range is
    // saved as loopback.
    fun setBindAddress(ctx: Context, value: String) {
        val address = Net.candidateOrLoopback(value)
        Access.exclusive {
            if (address != bindAddress(ctx)) record(ctx, "bind_address", "address" to address) { putString(KEY_BIND, address) }
        }
        applyHost(ctx)
    }

    fun setStartOnBoot(ctx: Context, value: Boolean) =
        prefs(ctx).edit().putBoolean(KEY_BOOT, value).apply()

    fun keepAwake(ctx: Context) = prefs(ctx).getBoolean("keep_awake", true)

    fun setKeepAwake(ctx: Context, value: Boolean) = Access.exclusive {
        prefs(ctx).edit().putBoolean("keep_awake", value).apply()
        KeepAwake.setting(value)
    }

    // on by default: the per-token authorization rules apply (see Permissions), so
    // a token alone cannot drive the device. turning this off skips per-token rules.
    // the keep-awake cap can still block unattended commands for up to 120 seconds.
    fun requireApproval(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_APPROVAL, true)

    fun setRequireApproval(ctx: Context, value: Boolean) = Access.exclusive {
        if (requireApproval(ctx) != value) record(ctx, "require_approval", "on" to value) { putBoolean(KEY_APPROVAL, value) }
    }

    // always on: every command must carry a valid token and nothing can turn that
    // off. it remains only so status can report it; a pref saved by an older
    // version is ignored.
    fun requireAuth(): Boolean = true

    // the intents surface is gated at the component level: disabling the receiver
    // removes the intent endpoint entirely rather than relying on a runtime flag.
    fun setIntents(ctx: Context, value: Boolean) {
        set(ctx, Surface.INTENTS, value)
        val state = if (value) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        ctx.applicationContext.packageManager.setComponentEnabledSetting(
            ComponentName(ctx.applicationContext, CommandReceiver::class.java),
            state,
            PackageManager.DONT_KILL_APP,
        )
    }

    fun setHttp(ctx: Context, value: Boolean) {
        set(ctx, Surface.HTTP, value)
        applyHost(ctx)
    }

    fun setMcp(ctx: Context, value: Boolean) {
        set(ctx, Surface.MCP, value)
        applyHost(ctx)
    }

    // the general tab's global kill switch reflects whether mimic is active at all
    // (any surface on) and, when turned off, disables every surface.
    fun anySurface(ctx: Context): Boolean = intents(ctx) || http(ctx) || mcp(ctx)

    // global on/off for all three surfaces. off: remember which were on, then
    // disable everything -- the intents receiver and the http/mcp server (whose
    // notification then clears). on: restore the remembered set, or the localhost
    // server (http + mcp) if nothing was on.
    fun setAllSurfaces(ctx: Context, value: Boolean) {
        // each surface is an edit, and a record, of its own (see set).
        if (value) {
            Access.exclusive { record(ctx, "kill_switch", "surfaces_on" to true) }
            val snap = prefs(ctx).getString(KEY_KILL, "") ?: ""
            val none = snap.isEmpty()
            setIntents(ctx, "i" in snap)
            setHttp(ctx, "h" in snap || none)
            setMcp(ctx, "m" in snap || none)
        } else {
            val snap = buildString {
                if (intents(ctx)) append("i")
                if (http(ctx)) append("h")
                if (mcp(ctx)) append("m")
            }
            Access.exclusive { record(ctx, "kill_switch", "surfaces_on" to false) { putString(KEY_KILL, snap) } }
            setIntents(ctx, false)
            setHttp(ctx, false)
            setMcp(ctx, false)
        }
    }

    // start or stop the foreground HostService to match the http/mcp prefs.
    fun applyHost(ctx: Context) {
        val app = ctx.applicationContext
        val intent = Intent(app, HostService::class.java)
        if (http(app) || mcp(app)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) app.startForegroundService(intent)
            else app.startService(intent)
        } else {
            app.stopService(intent)
        }
    }

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
