package com.khimaros.mimic

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONException
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

// a dark, minimal onboarding screen split into bottom tabs: general (accessibility
// + draw-over status, require-approval, boot, and a global "enable mimic" kill
// switch at the bottom), clients (pairing + per-client list with each client's
// grants), surfaces (intents/http/mcp + bind), blocked (see Blocklist), and audit (see
// AuditLog). the kill switch and the three
// surface toggles share state and stay in sync. plain framework widgets, no
// androidx; no state of its own beyond AppState/TokenStore/Permissions.
class MainActivity : Activity() {

    private lateinit var serviceStatus: TextView
    private lateinit var creds: TextView
    private lateinit var clients: LinearLayout
    private lateinit var address: TextView
    private lateinit var bindWarning: TextView
    private lateinit var overlayState: TextView
    private lateinit var pages: List<View>
    private lateinit var tabs: List<Button>
    private lateinit var palette: Palette

    // the three surfaces share state with a global "enable mimic" kill switch on
    // the general tab; these stay in sync. `syncing` suppresses the listener
    // feedback while reflecting one switch in the others.
    private lateinit var swMaster: Switch
    private lateinit var swIntents: Switch
    private lateinit var swHttp: Switch
    private lateinit var swMcp: Switch
    private var syncing = false

    // the bind options and the selected (saved) address. the server may be on
    // another one, or none: see HostService.boundAddress.
    private var bindOptions: List<String> = emptyList()
    private var currentBind: String = Net.LOOPBACK

    // the server starts, stops, and falls back on its own time; follow it.
    private val boundListener: () -> Unit = { updateAddress() }

    // a client pairing over http mints a token from a server worker thread, off
    // the ui; refresh the list live so it does not require an exit/reopen. always
    // posted, so that it never runs inside whatever made the change. the same goes for a
    // remembered answer, and for either one failing to save.
    private val storageListener: () -> Unit = { clients.post { refresh() } }

    // a change made from the ui has ended (see change).
    private val changedListener: () -> Unit = { refresh() }

    // ticks down the visible pairing code, clearing it once used or expired.
    private val ticker = Handler(Looper.getMainLooper())
    private var countdown: Runnable? = null

    // goes up whenever what is shown and copied as the latest credential is outdated: the
    // user asks for another one, or revokes all, or this activity is paused (it may be
    // replaced then). a result that comes later than that is neither shown nor copied. main
    // thread only.
    private var presenting = 0

    // whether the audit tab is the one that shows.
    private var auditShown = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        palette = Palette.of(this)
        palette.styleMainControls(this)
        serviceStatus = findViewById(R.id.service_status)
        creds = findViewById(R.id.creds)
        clients = findViewById(R.id.clients)
        overlayState = findViewById(R.id.overlay_state)
        setupTabs()
        setupBlocked()
        findViewById<Button>(R.id.audit_export).setOnClickListener { chooseExport() }
        findViewById<Button>(R.id.audit_clear).setOnClickListener { confirmClearAudit() }

        findViewById<Button>(R.id.open_settings).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        // the code and token are copied to the clipboard the moment they are
        // shown, so the common path is one tap.
        findViewById<Button>(R.id.start_pairing).setOnClickListener {
            presenting++
            val code = TokenStore.startPairing(applicationContext, System.currentTimeMillis())
                ?: return@setOnClickListener tellClock()
            Clipboard.copySecret(this, code, Defaults.PAIRING_WINDOW_MS)
            startCountdown(code)
        }
        findViewById<Button>(R.id.legacy_token).setOnClickListener {
            if (WallClock.behind(System.currentTimeMillis())) return@setOnClickListener tellClock()
            val mine = ++presenting
            stopCountdown()
            creds.text = ""
            change({ TokenStore.beginMintLegacy(applicationContext, Defaults.KIND_LEGACY) }) { rec ->
                // saving can take a while, so there may be a newer code or token by now. or
                // "revoke all" may have cancelled this one, or revoked it just now, and a
                // token that does not work is neither shown nor copied.
                if (mine == presenting && rec != null && TokenStore.current(applicationContext, rec) != null) {
                    creds.text = getString(R.string.legacy_fmt, Defaults.TOKEN_COPY_MS / 1000, time(rec.expires), rec.token)
                    Clipboard.copySecret(this, rec.token, Defaults.TOKEN_COPY_MS)
                }
            }
        }
        findViewById<Button>(R.id.clear_paired).setOnClickListener {
            val mine = ++presenting
            stopCountdown()
            creds.text = ""
            change({ TokenStore.beginClear(applicationContext) }) {
                if (mine == presenting) creds.text = getString(R.string.cleared)
            }
        }

        // the global "enable mimic" kill switch (general tab) and the three per-
        // surface toggles (surfaces tab; the http/mcp labels carry the full url via
        // updateAddress) drive the same prefs, so each reflects the others.
        swMaster = findViewById(R.id.sw_master)
        swIntents = findViewById(R.id.sw_intents)
        swHttp = findViewById(R.id.sw_http)
        swMcp = findViewById(R.id.sw_mcp)
        wireSurface(swIntents, AppState.intents(this), false) { AppState.setIntents(this, it); syncMaster() }
        wireSurface(swHttp, AppState.http(this), true) { AppState.setHttp(this, it); syncMaster() }
        wireSurface(swMcp, AppState.mcp(this), true) { AppState.setMcp(this, it); syncMaster() }
        wireSurface(swMaster, AppState.anySurface(this), true) { AppState.setAllSurfaces(this, it); syncSurfaceSwitches() }
        findViewById<Switch>(R.id.sw_awake).apply {
            isChecked = AppState.keepAwake(this@MainActivity)
            setOnCheckedChangeListener { _, on -> AppState.setKeepAwake(this@MainActivity, on) }
        }
        findViewById<Button>(R.id.grant_overlay).setOnClickListener {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        findViewById<Switch>(R.id.sw_boot).apply {
            isChecked = AppState.startOnBoot(this@MainActivity)
            setOnCheckedChangeListener { _, checked -> AppState.setStartOnBoot(this@MainActivity, checked) }
        }
        setupBind()
    }

    // bottom tabs: show one page at a time, dim the inactive tab labels.
    private fun setupTabs() {
        pages = listOf(R.id.page_general, R.id.page_surfaces, R.id.page_clients, R.id.page_blocked, R.id.page_audit, R.id.page_settings)
            .map { findViewById<View>(it) }
        tabs = listOf(R.id.tab_general, R.id.tab_surfaces, R.id.tab_clients, R.id.tab_blocked, R.id.tab_audit, R.id.tab_settings)
            .map { findViewById<Button>(it) }
        tabs.forEachIndexed { i, b -> b.setOnClickListener { showTab(i) } }
        findViewById<Button>(R.id.assistants).setOnClickListener { showTab(2) }
        findViewById<Button>(R.id.blocked).setOnClickListener { showTab(3) }
        findViewById<Button>(R.id.turn_off).setOnClickListener {
            AppState.setAllSurfaces(this, false)
            syncSurfaceSwitches()
            syncMaster()
        }
        findViewById<Button>(R.id.details).setOnClickListener {
            val log = findViewById<TextView>(R.id.audit_list)
            log.visibility = if (log.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            (it as Button).text = if (log.visibility == View.VISIBLE) "Hide technical details" else "Technical details"
        }
        for (id in listOf(R.id.rule_search, R.id.block_search)) {
            findViewById<EditText>(id).addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) { refresh() }
            })
        }
        showTab(0)
    }

    private fun showTab(index: Int) {
        findViewById<View>(R.id.content_scroll).scrollTo(0, 0)
        ticker.removeCallbacks(homeTick)
        pages.forEachIndexed { i, p -> p.visibility = if (i == index) View.VISIBLE else View.GONE }
        tabs.forEachIndexed { i, b ->
            b.isSelected = i == index || i == 5 && index in 1..3
            b.setTextColor(if (b.isSelected) palette.accent else palette.muted)
        }
        // keeps the log, and a token or code on the clients tab, out of screenshots, screen
        // recordings, and the picture of this app in recents. a client that dumps the screen gets
        // them masked (see NodeTree.secret).
        auditShown = pages[index].id == R.id.page_audit || index == 0
        if (auditShown || pages[index].id == R.id.page_clients) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        observeAudit()
    }

    private var resumed = false
    private var auditRefresh: AuditRefresh? = null
    private val readAudit = Runnable {
        auditRefresh?.let {
            it.begin()
            refreshAudit(it)
        }
    }

    private fun observeAudit() {
        if (!resumed || !auditShown) {
            auditRefresh?.close()
            auditRefresh = null
            ticker.removeCallbacks(readAudit)
            if (!auditShown) findViewById<TextView>(R.id.audit_list).text = ""
            return
        }
        if (auditRefresh != null) { auditRefresh?.request(); return }
        val refresh = AuditRefresh { ticker.postDelayed(readAudit, 300L) }
        auditRefresh = refresh
        refresh.begin()
        AuditChanges.observers.add(refresh)
        refreshAudit(refresh)
    }

    private val homeTick = Runnable { updateHome() }

    private fun updateHome() {
        ticker.removeCallbacks(homeTick)
        if (!resumed || pages.first().visibility != View.VISIBLE) return
        val session = Sessions.home()
        findViewById<TextView>(R.id.session_status).text = session?.second ?: when {
            !AppState.anySurface(this) -> "Access is off. No assistant can make requests."
            !MimicService.isEnabled() -> "No session. Open Settings to connect the accessibility service."
            else -> "No active session. You decide when to allow a request."
        }
        findViewById<Button>(R.id.home_pause).apply {
            visibility = if (session == null) View.GONE else View.VISIBLE
            isEnabled = !Access.exclusive { Sessions.paused() }
            text = if (isEnabled) "Pause" else "Paused"
            setOnClickListener { Sessions.pause(); updateHome() }
        }
        findViewById<Button>(R.id.home_stop).apply {
            visibility = if (session == null) View.GONE else View.VISIBLE
            setOnClickListener { session?.let { Sessions.stop(this@MainActivity, it.first) }; updateHome() }
        }
        if (session != null) ticker.postDelayed(homeTick, 1000)
    }

    private fun latest(line: String): String = runCatching {
        val event = JSONObject(line.substringAfter(' '))
        val what = event.optString("cmd", event.getString("k")).replace('_', ' ').replace("client", "assistant")
        listOf(what, event.optString("outcome").replace('_', ' '), time(event.getLong("t")))
            .filter { it.isNotBlank() }.joinToString(" · ")
    }.getOrDefault("See Activity for details")

    private fun refreshAudit(refresh: AuditRefresh) {
        updateHome()
        val state = findViewById<TextView>(R.id.audit_state)
        val list = findViewById<TextView>(R.id.audit_list)
        findViewById<TextView>(R.id.session_receipt).text =
            "Session receipts\n" + Sessions.summary() + "\nBack in the overlay only navigates. Copies and edits cannot be undone here."
        val previous = Sessions.previousApp()?.takeUnless { Blocklist.blocks(this, it) }
        findViewById<Button>(R.id.session_undo).apply {
            visibility = if (previous != null) View.VISIBLE else View.GONE
            text = "Reopen previous app · $previous"
            setOnClickListener {
                if (previous != null && previous == Sessions.previousApp() &&
                    !Blocklist.blocks(this@MainActivity, previous)) {
                    Sessions.pause()
                    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                        .setPackage(previous).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try { startActivity(intent) } catch (_: RuntimeException) {
                        Toast.makeText(this@MainActivity, "Could not reopen the previous app", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        findViewById<Button>(R.id.session_resume).apply {
            visibility = if (Access.exclusive { Sessions.paused() }) View.VISIBLE else View.GONE
            setOnClickListener { MimicService.instance?.resumeSession(); auditRefresh?.request() }
        }
        if (list.text.isEmpty()) state.text = getString(R.string.audit_loading)
        val app = applicationContext
        AUDITOR.execute {
            val view = try { AuditLog.view(app, AUDIT_SHOWN) } catch (_: Exception) { null }
            val text = view?.lines?.asReversed()?.joinToString("\n\n") { auditEntry(it) } ?: ""
            ticker.post {
                if (auditRefresh === refresh) {
                    findViewById<TextView>(R.id.latest).text =
                        if (view == null) "Activity unavailable" else view.lines.lastOrNull()?.let { latest(it) } ?: "No activity yet"
                    state.text = auditState(view)
                    if (list.text != text) list.text = text
                    refresh.complete()
                }
            }
        }
    }

    private fun auditState(view: AuditChain.View?): String {
        val problem = view?.problem
        val about = when {
            view == null -> getString(R.string.audit_unreadable)
            problem != null -> getString(R.string.audit_damaged, problem)
            else -> getString(R.string.audit_whole, view.dropped + 1, view.last, view.hash)
        }
        val dropped = if (view != null && problem == null && view.dropped > 0) getString(R.string.audit_dropped, view.dropped) else null
        val failing = if (view != null && problem == null && AuditLog.failing) getString(R.string.audit_failing) else null
        val undeleted = if (view != null && view.undeleted > 0) getString(R.string.audit_undeleted, view.undeleted) else null
        val unbounded = if (view != null && !view.bounded) getString(R.string.audit_unbounded) else null
        return listOfNotNull(about, unbounded, dropped, failing, undeleted).joinToString("\n\n")
    }

    // an entry as it is read, not as it is saved: number, time, and kind, and then the rest.
    private fun auditEntry(line: String): String = try {
        val o = JSONObject(line.substringAfter(' '))
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date(o.getLong("t")))
        val rest = o.keys().asSequence().filter { it !in listOf("n", "t", "k") }.joinToString("  ") { "$it=${o.get(it)}" }
        "#${o.getLong("n")}  $time  ${o.getString("k")}\n$rest"
    } catch (_: JSONException) {
        line
    }

    // to a file that the user picks. not to a share sheet: that would show a piece of the log in
    // a window of another app, where a client may read it.
    private fun chooseExport() {
        // before a file is made for nothing. it is found out for sure in onActivityResult.
        if (AuditExport.busy()) return tellExportsBusy()
        val name = SimpleDateFormat("'phone-mcp-audit-'yyyyMMdd-HHmmss'.log'", Locale.ROOT).format(Date())
        val pick = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, name)
        try {
            startActivityForResult(pick, EXPORT_REQUEST)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.audit_not_exported, Toast.LENGTH_LONG).show()
        }
    }

    // android lets an app see the clipboard only from then on, and not in onResume yet.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) Clipboard.inFront(this)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val to = data?.data
        if (requestCode != EXPORT_REQUEST || resultCode != RESULT_OK || to == null) return
        val app = applicationContext
        val started = AuditExport.start(app, { app.contentResolver.openOutputStream(to) }) { ok ->
            tellAudit(app, if (ok) R.string.audit_exported else R.string.audit_not_exported)
        }
        if (!started) tellExportsBusy()
    }

    private fun tellExportsBusy() {
        Toast.makeText(this, R.string.audit_export_busy, Toast.LENGTH_LONG).show()
    }

    // the only way to clear the log.
    private fun confirmClearAudit() {
        AlertDialog.Builder(this)
            .setTitle(R.string.audit_clear_title)
            .setMessage(R.string.audit_clear_warning)
            .setNegativeButton(R.string.audit_keep, null)
            .setPositiveButton(R.string.audit_clear) { _, _ ->
                val app = applicationContext
                AUDITOR.execute {
                    val ok = try { AuditLog.clear(app); true } catch (_: Exception) { false }
                    tellAudit(app, if (ok) R.string.audit_cleared else R.string.audit_not_cleared)
                }
            }
            .show()
    }

    // say how something with the log went, from any thread, and show the log as it is now.
    private fun tellAudit(app: Context, text: Int) {
        ticker.post {
            Toast.makeText(app, text, Toast.LENGTH_LONG).show()
            auditRefresh?.request()
        }
    }

    // populate the bind-interface spinner (loopback, then each detected vpn
    // tunnel ip). the copyable address line below it shows where the server is.
    private fun setupBind() {
        address = findViewById(R.id.address)
        bindWarning = findViewById(R.id.bind_warning)
        currentBind = AppState.bindAddress(this)

        val opts = LinkedHashMap<String, String>()
        opts[Net.LOOPBACK] = "${Net.LOOPBACK} (this device only)"
        for ((ip, name) in Net.tunnelAddresses()) opts[ip] = "$ip ($name, vpn)"
        opts.putIfAbsent(currentBind, currentBind)  // a saved ip that is gone now
        bindOptions = opts.keys.toList()

        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, opts.values.toList())
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        findViewById<Spinner>(R.id.bind_spinner).apply {
            this.adapter = adapter
            setSelection(bindOptions.indexOf(currentBind).coerceAtLeast(0))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    val chosen = bindOptions[pos]
                    if (chosen != currentBind) {
                        currentBind = chosen
                        AppState.setBindAddress(this@MainActivity, chosen)
                        updateAddress()
                    }
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
        findViewById<Button>(R.id.copy_address).setOnClickListener { addressValue()?.let { Clipboard.copy(this, it) } }
        updateAddress()
    }

    // where the server listens now, which is not always the selected address; null
    // when it does not listen.
    private fun addressValue(): String? = HostService.boundAddress?.let { "http://$it:${Host.PORT}" }

    private fun updateAddress() {
        val base = addressValue()
        address.text = if (base == null) getString(R.string.address_none) else getString(R.string.address_fmt, base)
        findViewById<Button>(R.id.copy_address).isEnabled = base != null
        swHttp.text = if (base == null) getString(R.string.sw_http_none) else getString(R.string.sw_http, base)
        swMcp.text = if (base == null) getString(R.string.sw_mcp_none) else getString(R.string.sw_mcp, base)

        // warn about the vpn if the server is on one, or would be once turned on;
        // otherwise say why the selected address is not in use.
        val effective = HostService.boundAddress ?: currentBind.takeIf { Net.isBindAllowed(it) } ?: Net.LOOPBACK
        bindWarning.visibility =
            if (Net.isLoopback(currentBind) && Net.isLoopback(effective)) View.GONE else View.VISIBLE
        bindWarning.text =
            if (Net.isLoopback(effective)) getString(R.string.bind_unavailable, currentBind)
            else getString(R.string.bind_warning)
    }

    private val awakeListener: () -> Unit = {
        findViewById<Switch>(R.id.sw_awake).setText(
            if (KeepAwake.windowFailed) R.string.awake_failed else R.string.keep_awake
        )
    }

    override fun onResume() {
        super.onResume()
        KeepAwake.onWindowChanged = awakeListener
        awakeListener()
        // the host server process may have been killed (reinstall, swipe-away)
        // while its surface prefs stay on; reconcile so opening the app brings
        // the server back up to match the toggles.
        AppState.applyHost(this)
        showState(serviceStatus, R.string.service_state, MimicService.isEnabled())
        showState(overlayState, R.string.overlay_state, Settings.canDrawOverlays(this))
        Storage.onChanged = storageListener  // before the refresh, to miss nothing
        if (!Storage.loaded()) SAVER.execute { Storage.load(applicationContext) }
        refresh()
        HostService.onBoundChanged = boundListener
        updateAddress()
        onChanged = changedListener
        resumed = true
        observeAudit()
    }

    override fun onPause() {
        presenting++
        ticker.removeCallbacks(homeTick)
        resumed = false
        observeAudit()
        if (KeepAwake.onWindowChanged === awakeListener) KeepAwake.onWindowChanged = null
        if (HostService.onBoundChanged === boundListener) HostService.onBoundChanged = null
        if (Storage.onChanged === storageListener) Storage.onChanged = null
        if (onChanged === changedListener) onChanged = null
        stopCountdown()
        super.onPause()
    }

    // show the pairing code and tick its remaining time each second; clear it the
    // moment the window closes (a client redeemed it) or the timeout is reached.
    private fun startCountdown(code: String) {
        stopCountdown()
        val r = object : Runnable {
            override fun run() {
                val now = System.currentTimeMillis()
                if (!TokenStore.pairingActive(now)) {
                    creds.text = ""
                    countdown = null
                    return
                }
                val secs = (TokenStore.pairingRemainingMs(now) + 999) / 1000
                creds.text = getString(R.string.code_fmt, secs, code)
                ticker.postDelayed(this, 1000)
            }
        }
        countdown = r
        ticker.post(r)
    }

    private fun stopCountdown() {
        countdown?.let { ticker.removeCallbacks(it) }
        countdown = null
    }

    // make a change to the clients or their grants. begin runs here and now, so that what
    // takes access away does not wait behind other changes that are being saved. it
    // returns the rest, which runs off the main thread, since it returns only once the
    // change is saved, which can take a while (see TokenStore and Storage). until then
    // nothing on screen says it is done: the list is not rebuilt, and done runs only if it
    // was saved, or cancelled by a later change (see beginMintLegacy). if it was not, a toast
    // says so, even if this activity is gone by then, and the rebuilt list says what was not
    // saved. if it was, but might not survive a power loss, Storage.give has its own toast.
    private fun <T> change(begin: () -> (() -> T), done: (T) -> Unit = {}) {
        val app = applicationContext
        val save = begin()
        changing++
        SAVER.execute {
            val saved = try { Saved(save()) } catch (_: Storage.NotSaved) { null }
            ticker.post {
                changing--
                if (saved != null) done(saved.result)
                else Toast.makeText(app, R.string.not_saved_toast, Toast.LENGTH_LONG).show()
                onChanged?.invoke()  // this activity may have been replaced meanwhile
            }
        }
    }

    // rebuild the clients list (clients tab): one block per token.
    private fun refresh() {
        // change does this when it ends. but a new activity has no list yet, and without
        // one nobody could be revoked until then.
        if (changing > 0 && clients.childCount > 0) return
        clients.removeAllViews()
        // the first read of the disk is not done here either (see onResume). until it is,
        // there is nothing to change.
        val loaded = Storage.loaded()
        refreshBlocked(loaded)
        for (id in listOf(R.id.start_pairing, R.id.legacy_token, R.id.clear_paired))
            findViewById<Button>(id).isEnabled = loaded
        if (!loaded) {
            clients.addView(mutedText(getString(R.string.loading)))
            return
        }
        showNotSaved(Storage.problem(), Storage.failures())
        showClock()
        val records = TokenStore.list(this)
        findViewById<Button>(R.id.assistants).text = "Assistants · ${records.size}"
        if (records.isEmpty()) {
            clients.addView(mutedText(getString(R.string.no_clients)))
            return
        }
        val query = findViewById<EditText>(R.id.rule_search).text.toString().trim()
        for (r in records) {
            if (query.isBlank() || "${r.label} ${r.id}".contains(query, true) ||
                Permissions.rules(this, r.id).any { "${it.cls} ${it.target} ${if (it.allow) "allow" else "deny"}".contains(query, true) })
                clients.addView(clientRow(r))
        }
    }

    // above the list too: that the clock was set back, and the only way to say that it is right.
    private fun showClock() {
        val now = System.currentTimeMillis()
        if (!WallClock.behind(now)) return
        if (WallClock.eraIfBehind(now) == null) {
            clients.addView(mutedText(getString(R.string.clock_unavailable)))
            return
        }
        clients.addView(mutedText(getString(R.string.clock_behind)))
        clients.addView(Button(this).apply {
            text = getString(R.string.trust_clock)
            contentDescription = getString(R.string.trust_clock)
            palette.styleButton(this, compact = true)
            // not while the saved clients cannot be read: see TokenStore.beginTrustClock.
            isEnabled = Storage.problem() !in listOf(Storage.Problem.UNREADABLE, Storage.Problem.OLD_FORMAT)
            setOnClickListener { confirmTrustClock() }
        })
    }

    // it ends every token, so the user is asked just that, with what the clock says.
    private fun confirmTrustClock() {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.trust_clock_title, time(System.currentTimeMillis())))
            .setMessage(R.string.trust_clock_warning)
            .setNegativeButton(R.string.trust_clock_no, null)
            .setPositiveButton(R.string.trust_clock) { _, _ ->
                change({ TokenStore.beginTrustClock(applicationContext) }) { trusted ->
                    if (!trusted) Toast.makeText(this, R.string.clock_not_trusted, Toast.LENGTH_LONG).show()
                }
            }
            .show()
    }

    // clients are neither added nor renewed while the clock is behind.
    private fun tellClock() {
        val message = if (WallClock.eraIfBehind(System.currentTimeMillis()) == null)
            R.string.clock_unavailable else R.string.clock_refused
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        refresh()
    }

    private fun setupBlocked() {
        val input = findViewById<EditText>(R.id.block_input)
        findViewById<Button>(R.id.block_add).setOnClickListener {
            val pkg = input.text.toString().trim()
            if (Blocklist.isPackage(pkg)) {
                input.text.clear()
                change({ Blocklist.beginAdd(applicationContext, pkg) })
            } else {
                Toast.makeText(this, R.string.bad_package, Toast.LENGTH_LONG).show()
            }
        }
    }

    // the blocked tab: one row per app. while the saved state cannot be read nothing can be
    // changed here, since saving would replace it, and the saved clients would be gone.
    private fun refreshBlocked(loaded: Boolean) {
        val list = findViewById<LinearLayout>(R.id.blocked_list)
        val editable = loaded && Storage.problem() !in listOf(Storage.Problem.UNREADABLE, Storage.Problem.OLD_FORMAT)
        findViewById<Button>(R.id.block_add).isEnabled = editable
        list.removeAllViews()
        if (!loaded) return
        val packages = Blocklist.list(this)
        findViewById<Button>(R.id.blocked).text = "Blocked apps · ${packages.size}"
        val query = findViewById<EditText>(R.id.block_search).text.toString().trim()
        for (pkg in packages) if (pkg.contains(query, true)) list.addView(blockedRow(pkg, editable))
    }

    private fun blockedRow(pkg: String, editable: Boolean): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        row.addView(TextView(this).apply {
            text = Blocklist.SEED[pkg]?.let { getString(R.string.blocked_row_fmt, it, pkg) } ?: pkg
            setTextColor(palette.fg)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(Button(this).apply {
            text = getString(R.string.unblock)
            contentDescription = getString(R.string.unblock_desc, pkg)
            palette.styleButton(this, compact = true)
            isEnabled = editable
            setOnClickListener { confirmUnblock(pkg) }
        })
        return row
    }

    // the only way to take an app off the list.
    private fun confirmUnblock(pkg: String) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.unblock_title, pkg))
            .setMessage(if (pkg in Blocklist.SEED) R.string.unblock_seeded_warning else R.string.unblock_warning)
            .setNegativeButton(R.string.keep_blocked, null)
            .setPositiveButton(R.string.unblock) { _, _ -> change({ Blocklist.beginRemove(applicationContext, pkg) }) }
            .show()
    }

    // above the list: what is wrong with the copy on disk, and each change that was not made
    // because it could not be saved. trying again does both, except for a new client, which
    // has to be added again; dismissing gives up on the second, but the first stays until
    // it is solved. for data in the old format there is nothing to try again, only to start
    // over.
    private fun showNotSaved(problem: Storage.Problem?, failures: List<Storage.Offer>) {
        if (problem == null && failures.isEmpty() && !WallClock.needsCheckpoint()) return
        when (problem) {
            Storage.Problem.UNREADABLE -> R.string.unreadable
            Storage.Problem.OLD_FORMAT -> R.string.old_format
            Storage.Problem.NOT_SAVED -> R.string.not_saved
            null -> null
        }?.let { clients.addView(mutedText(getString(it))) }
        for (f in failures) clients.addView(mutedText(f.text(this)))
        val retry = {
            WallClock.ensureCoverage(applicationContext)
            Storage.retry(applicationContext)
        }
        val again = problem != null && problem != Storage.Problem.OLD_FORMAT
        if (again || failures.any { it.again } || WallClock.needsCheckpoint()) clients.addView(Button(this).apply {
            text = getString(R.string.retry_save)
            contentDescription = getString(R.string.retry_save)
            palette.styleButton(this, compact = true)
            setOnClickListener {
                isEnabled = false
                change({ retry })
            }
        })
        if (failures.isEmpty()) return
        clients.addView(Button(this).apply {
            text = getString(R.string.dismiss_not_saved)
            contentDescription = getString(R.string.dismiss_not_saved)
            palette.styleButton(this, compact = true)
            setOnClickListener {
                Storage.dismissFailures()
                refresh()
            }
        })
    }

    // one client: a neutral card (label/id/kind, revoke) followed by
    // its authorization grants, each individually revocable.
    private fun clientRow(r: TokenStore.Record): View {
        val pad = dp(16)
        val gap = dp(10)
        val block = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            palette.styleCard(this)
            setPadding(pad, gap, pad, gap)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = gap }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = getString(R.string.client_row_fmt, r.label, r.id, r.kind)
            setTextColor(palette.fg)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(Button(this).apply {
            text = getString(R.string.revoke)
            // a stable, non-uppercased handle the e2e (and a human) can target.
            contentDescription = getString(R.string.revoke_desc, r.id)
            palette.styleButton(this, compact = true)
            setOnClickListener {
                isEnabled = false
                change({ TokenStore.beginRevoke(applicationContext, r.id) })
            }
        })
        block.addView(header)
        block.addView(expiryRow(r))
        for (g in Permissions.rules(this, r.id)) block.addView(grantRow(r.id, g))
        return block
    }

    // when the client's token stops working, or that it has, when it was last used, and the only way
    // to renew it.
    private fun expiryRow(r: TokenStore.Record): View {
        val now = System.currentTimeMillis()
        val valid = r.valid(now)
        val until = when {
            valid -> getString(R.string.expires_fmt, time(r.expires))
            r.expired(now) -> getString(R.string.expired_fmt, time(r.expires))
            WallClock.behind(now) && WallClock.eraIfBehind(now) == null -> getString(R.string.clock_unavailable)
            else -> getString(R.string.expiry_clock_fmt, time(r.expires))
        }
        val used = TokenStore.lastUsed(r.id)?.let { getString(R.string.used_fmt, time(it)) } ?: getString(R.string.not_used)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        row.addView(TextView(this).apply {
            text = getString(R.string.expiry_row_fmt, until, used)
            setTextColor(if (valid) palette.muted else palette.fg)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(Button(this).apply {
            text = getString(R.string.renew)
            contentDescription = getString(R.string.renew_desc, r.id)
            palette.styleButton(this, compact = true)
            setOnClickListener {
                isEnabled = false
                change({ TokenStore.beginRenew(applicationContext, r.id) }) { renewed ->
                    if (!renewed && WallClock.behind(System.currentTimeMillis())) tellClock()
                }
            }
        })
        return row
    }

    private fun time(ms: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(ms))

    private fun grantRow(tokenId: String, g: Permissions.Rule): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(6), 0, 0)
        }
        val target = if (g.target == Permissions.TARGET_ANY) "any app" else g.target
        row.addView(TextView(this).apply {
            text = getString(R.string.grant_row_fmt, if (g.allow) "inactive legacy allow" else "deny", g.cls, target)
            setTextColor(palette.muted)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(Button(this).apply {
            text = getString(R.string.revoke)
            contentDescription = getString(R.string.revoke_desc, g.id)
            palette.styleButton(this, compact = true)
            setOnClickListener {
                isEnabled = false
                change({ Permissions.beginRevoke(applicationContext, tokenId, g.id) })
            }
        })
        return row
    }

    // a "<thing>: enabled/disabled" line, accented when enabled, muted otherwise.
    private fun showState(view: TextView, fmt: Int, enabled: Boolean) {
        view.text = getString(fmt, getString(if (enabled) R.string.enabled else R.string.disabled))
        view.setTextColor(if (enabled) palette.ok else palette.muted)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun mutedText(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(palette.muted)
    }

    // wire a surface switch (master/intents/http/mcp). a programmatic (sync) change
    // is ignored so reflecting one switch in another does not re-run the action; a
    // user enable of a server surface first requests the notification permission.
    private fun wireSurface(sw: Switch, initial: Boolean, notify: Boolean, action: (Boolean) -> Unit) {
        sw.isChecked = initial
        sw.setOnCheckedChangeListener { _, checked ->
            if (syncing) return@setOnCheckedChangeListener
            if (checked && notify) ensureNotificationPermission()
            action(checked)
        }
    }

    // reflect a per-surface change in the global kill switch (on if any surface is).
    private fun syncMaster() {
        syncing = true
        swMaster.isChecked = AppState.anySurface(this)
        syncing = false
    }

    // reflect the kill switch (which set all three surfaces) in the per-surface ones.
    private fun syncSurfaceSwitches() {
        syncing = true
        swIntents.isChecked = AppState.intents(this)
        swHttp.isChecked = AppState.http(this)
        swMcp.isChecked = AppState.mcp(this)
        syncing = false
    }

    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    // what a change that did not fail returned, which may be null.
    private class Saved<T>(val result: T)

    // like a change, these can outlive the activity it was made from. the two vars are
    // for the main thread only.
    private companion object {
        const val AUDIT_SHOWN = 200  // entries; an export has all of them
        const val EXPORT_REQUEST = 2
        // one at a time, in order. only for saving changes, and the first load: a revocation
        // counts at once, but it is safe from a restart only once it has had its turn here.
        // so nothing here may wait for the audit log.
        val SAVER = Executors.newSingleThreadExecutor()

        // for the files of the audit log, but not for exports: see AuditExport.
        val AUDITOR = Executors.newSingleThreadExecutor()
        var changing = 0
        var onChanged: (() -> Unit)? = null
    }
}
