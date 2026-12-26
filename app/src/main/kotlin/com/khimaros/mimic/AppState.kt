package com.khimaros.mimic

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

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
        if (changed) prefs(ctx).edit().putBoolean(key(surface), value).apply()
        changed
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
        prefs(ctx).edit().putString(KEY_BIND, Net.candidateOrLoopback(value)).apply()
        applyHost(ctx)
    }

    fun setStartOnBoot(ctx: Context, value: Boolean) =
        prefs(ctx).edit().putBoolean(KEY_BOOT, value).apply()

    // on by default: the per-token authorization rules apply (see Permissions), so
    // a token alone cannot drive the device. when off, every authenticated request
    // runs (the token is the only gate).
    fun requireApproval(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_APPROVAL, true)

    fun setRequireApproval(ctx: Context, value: Boolean) =
        prefs(ctx).edit().putBoolean(KEY_APPROVAL, value).apply()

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
        if (value) {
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
            prefs(ctx).edit().putString(KEY_KILL, snap).apply()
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
