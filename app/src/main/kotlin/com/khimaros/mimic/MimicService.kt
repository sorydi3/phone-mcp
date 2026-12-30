package com.khimaros.mimic

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.ScreenshotResult
import android.accessibilityservice.AccessibilityService.TakeScreenshotCallback
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Region
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

// the live accessibility connection. a process-wide singleton so CommandReceiver
// (same process) can call straight into it. holds no command state -- every view
// and interaction is computed fresh from the current window.
class MimicService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: MimicService? = null
            private set

        fun isEnabled(): Boolean = instance != null

        // whether a scroll step of the default duration, begun now, would be in time: see endOf.
        fun scrollFits(endBy: Long): Boolean = SystemClock.uptimeMillis() +
            Defaults.SCROLL_DURATION_MS + Defaults.SCROLL_HOLD_MS + Defaults.GESTURE_MARGIN_MS <= endBy

        // android itself: the bars and the shade are windows of these.
        private val SYSTEM_OWNERS = setOf("com.android.systemui", "android")

        // where a tap opens other apps, besides home apps: the shade and recents, and
        // android's choosers.
        private val APP_OPENERS = SYSTEM_OWNERS + "com.android.intentresolver"

        // all of the below are of the process, not of one service: android may replace the
        // service while requests that began with the old one still go on.

        // one request at a time has the turn: from before its prompt until the command that
        // the user approved in it has ended. the next prompt would otherwise come up over the
        // app that this command is for, and the command would be refused.
        private val promptTurn = ReentrantLock(true)

        // a gesture holds it from its checks until it has ended, and a prompt takes it before
        // it comes up. so a gesture either ends before the prompt is there, or sees that it
        // is. taken after promptTurn, never before it, and never on the main thread.
        private val screen = ReentrantLock(true)

        // prompts that are on screen, or about to be, or not quite gone. raised only with
        // screen held. android's list of windows is not enough: it may be a moment old.
        private val promptsUp = AtomicInteger()

        // a gesture that may have left the finger down (its latch), or null: it should long
        // have ended, but android has not said so, or the part that lifts the finger is yet
        // to end. set only with screen held. no prompt comes up meanwhile.
        private val unended = AtomicReference<CountDownLatch?>(null)
    }

    private val controls by lazy { SessionControls(this) }

    internal fun refreshControls() = controls.refresh()

    internal fun appName(pkg: String): String = runCatching {
        val label = packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0))
        "$label ($pkg)"
    }.getOrDefault(pkg)

    // change the session controls only while no gesture is between its checks and its end.
    // false: one is, and nothing was changed. main thread, so it never waits. a gesture that
    // timed out has let go of screen, but may still have the finger down: see unended.
    internal fun betweenGestures(change: () -> Unit): Boolean {
        if (!screen.tryLock()) return false
        try {
            if (gestureUnended()) return false
            change()
        } finally {
            screen.unlock()
        }
        return true
    }

    internal fun attachControls(attach: () -> Unit) {
        betweenGestures { if (!promptUp()) attach() }
    }

    internal fun resumeSession() {
        if (!KeepAwake.unlocked() || !Access.exclusive { KeepAwake.interactive() } || promptUp()) return
        val front = foregroundPackage() ?: return
        if (!Blocklist.blocks(this, front)) Sessions.resume(front)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        KeepAwake.connect(this)
        Sessions.connect(this)
        controls.refresh()
        instance = this
        unended.set(null)  // android tells a new service nothing about the old one's gestures
    }

    override fun onUnbind(intent: Intent?): Boolean {
        disconnected()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        disconnected()
        super.onDestroy()
    }

    private fun disconnected() {
        if (instance !== this) return
        interruptPrompt()
        controls.close()
        Access.exclusive { Sessions.kill() }
        KeepAwake.disconnect(this)
        instance = null
        unended.set(null)
    }

    // how often a window came, went, or changed: see captureScreenshot.
    private val windowChanges = AtomicInteger()

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val type = event?.eventType ?: return
        if (type == AccessibilityEvent.TYPE_WINDOWS_CHANGED || type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            windowChanges.incrementAndGet()
            if (instance === this && !promptUp() && Sessions.active()) controls.refresh()
        }
    }

    internal fun interruptPrompt() {
        cancelPrompt?.invoke()
    }

    private var cancelPrompt: (() -> Unit)? = null

    override fun onInterrupt() { Sessions.pause() }

    // ---- authorization prompt ----

    data class PromptOutcome(val allowed: Boolean, val scope: Permissions.Scope)

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var overlayView: View? = null

    internal fun promptUp(): Boolean = promptsUp.get() > 0

    internal fun gestureUnended(): Boolean = unended.get() != null

    // by: the request's one deadline (SystemClock.uptimeMillis) for being in line, for the
    // screen, and for the user's answer. how long it may still wait before its prompt is up.
    private fun spare(by: Long): Long = by - Defaults.PROMPT_MIN_MS - SystemClock.uptimeMillis()

    // both on the thread that asks. interrupting it ends the wait. false: not in time, and the
    // turn was not taken.
    fun takePromptTurn(by: Long): Boolean = promptTurn.tryLock(spare(by), TimeUnit.MILLISECONDS)

    fun endPromptTurn() = promptTurn.unlock()

    // show an allow/deny overlay over the foreground app and block (off the main
    // thread) until the user answers or it is too late (by). the caller has the turn, and
    // keeps it until what was approved has run. null means no answer in time. uses an
    // application overlay when the optional "draw over other apps" permission is granted,
    // else an accessibility overlay. refused (BUSY_ERROR) if it could not come up in time.
    // interrupting the caller (its request was revoked) takes the prompt down.
    // Launch approval is always for one resolved intent, with likely secrets masked.
    fun promptPermission(
        label: String, id: String, cls: String, target: String, intent: String?, by: Long, permit: Access.Permit? = null, capOnly: Boolean = false,
        preview: SessionPolicy.Preview? = null,
    ): PromptOutcome? {
        check(promptTurn.isHeldByCurrentThread) { "not this request's turn" }
        if (!screen.tryLock(spare(by), TimeUnit.MILLISECONDS)) throw Blocklist.Refused(Blocklist.BUSY_ERROR)
        try {
            // it may have been blocked during the wait for an earlier prompt or a gesture.
            if (Blocklist.blocks(this, target)) throw Blocklist.Refused(Blocklist.ERROR)
            if (gestureUnended() || spare(by) < 0) throw Blocklist.Refused(Blocklist.BUSY_ERROR)
            promptsUp.incrementAndGet()
        } finally {
            screen.unlock()
        }
        val shown = AtomicReference<View?>(null)
        try {
            val latch = CountDownLatch(1)
            val result = AtomicReference<PromptOutcome?>(null)
            mainHandler.post {
                // nor over an earlier prompt whose window could not be removed yet.
                if (instance !== this || !Access.exclusive { permit?.valid() != false && permit?.sessionCurrent() != false && !Sessions.paused() } || SystemClock.uptimeMillis() >= by || !removePrompt()) {
                    latch.countDown()
                    return@post
                }
                controls.hide()
                showPrompt(label, id, cls, target, intent, capOnly, preview) { result.set(it); latch.countDown() }
                shown.set(overlayView)
                if (overlayView != null && permit != null) {
                    cancelPrompt = { removePrompt(); latch.countDown() }
                    promptTicket = KeepAwake.begin(id, permit, cls, cls, promptBy = by)
                    KeepAwake.refresh()
                }
            }
            val answered = latch.await(by - SystemClock.uptimeMillis(), TimeUnit.MILLISECONDS)
            return if (answered) result.get() else null
        } finally {
            mainHandler.post { settlePrompt(shown.get()) }
        }
    }

    // the prompt counts as up until its own window is confirmed gone, however long that takes:
    // a leftover approval window must never pass for a harmless one. by then a later prompt may
    // be the one on screen, and is left alone.
    private fun settlePrompt(shown: View?) {
        if (shown != null && shown === overlayView && !removePrompt()) {
            mainHandler.postDelayed({ settlePrompt(shown) }, Defaults.SCREEN_POLL_MS)
            return
        }
        promptsUp.decrementAndGet()
        controls.refresh()
    }

    // the user has just answered a prompt, over some other app, and the answer could not
    // be saved. the clients tab says more, and offers to try again.
    fun tellNotSaved() = tell(R.string.not_saved_toast)

    // something is wrong with the saved clients, found at start: the ui may not be open.
    fun tellStorageProblem() = tell(R.string.storage_problem_toast)

    // from now on every command but status is refused, until the audit log can be written again.
    fun tellAuditProblem() = tell(R.string.audit_problem_toast)

    private fun tell(text: Int) {
        mainHandler.post { Toast.makeText(this, text, Toast.LENGTH_LONG).show() }
    }

    // Keep the last ID through removal until accessibility catches up.
    @Volatile private var promptId = -1

    private fun showPrompt(
        label: String, id: String, cls: String, target: String, intent: String?, capOnly: Boolean, preview: SessionPolicy.Preview?, onResult: (PromptOutcome) -> Unit,
    ) {
        val wm = getSystemService(WindowManager::class.java)
            ?: return onResult(PromptOutcome(false, Permissions.Scope.ONCE))
        val themed = ContextThemeWrapper(this, R.style.AppTheme)
        val view = LayoutInflater.from(themed).inflate(R.layout.permission_prompt, null)
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                promptId = runCatching { v.createAccessibilityNodeInfo().windowId }.getOrDefault(-1)
            }
            override fun onViewDetachedFromWindow(v: View) = Unit
        })
        Palette.of(themed).stylePrompt(view)
        val targetLabel = if (target == Permissions.TARGET_ANY) "any app" else appName(target)
        view.findViewById<TextView>(R.id.prompt_text).text =
            getString(if (capOnly) R.string.prompt_cap else R.string.prompt_fmt, label, id, ActionClass.verb(cls), targetLabel)
        if (preview?.unavailable == true) {
            view.findViewById<TextView>(R.id.prompt_title).setText(R.string.prompt_unavailable)
            view.findViewById<TextView>(R.id.prompt_text).text =
                getString(R.string.prompt_fmt, label, id, ActionClass.verb(cls), targetLabel)
            view.findViewById<Button>(R.id.prompt_allow).apply {
                setText(R.string.prompt_acknowledge)
                contentDescription = text
            }
        }
        val detail = listOfNotNull(preview?.text, intent?.let {
            getString(R.string.prompt_intent_fmt, SessionPolicy.maskIntent(it))
        }).joinToString("\n")
        val data = SessionPolicy.shares(cls, preview?.readsScreen == true)
        view.findViewById<TextView>(R.id.prompt_intent).apply {
            text = if (preview?.unavailable == true) detail else
                "$detail\n\n$data\nAllow once ends after this action."
            accessibilityTraversalBefore = R.id.prompt_allow
        }
        // Start at who is asking, never at a button. Focusing the details would skip the
        // identity in TalkBack, and scroll it away at large font sizes.
        view.findViewById<TextView>(R.id.prompt_text).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            requestFocus()
        }
        fun answer(allowed: Boolean, scope: Permissions.Scope) {
            removePrompt()
            val accepted = allowed && KeepAwake.unlocked() && Access.exclusive { KeepAwake.interactive() }
            onResult(PromptOutcome(accepted, if (accepted) scope else Permissions.Scope.ONCE))
        }
        view.findViewById<Button>(R.id.prompt_session).apply {
            visibility = if (!capOnly && intent == null && preview?.eligible == true) View.VISIBLE else View.GONE
            setOnClickListener { answer(true, Permissions.Scope.SESSION) }
        }
        view.findViewById<Button>(R.id.prompt_allow).setOnClickListener { answer(true, Permissions.Scope.ONCE) }
        view.findViewById<Button>(R.id.prompt_deny).setOnClickListener { answer(false, Permissions.Scope.ONCE) }
        // an application overlay is more robust (and uiautomator can drive it), but
        // needs the optional permission; fall back to the no-permission a11y overlay.
        val type = if (Settings.canDrawOverlays(this)) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_SECURE,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.CENTER }
        try {
            overlayView = view
            wm.addView(view, lp)
        } catch (_: Exception) {
            removePrompt()
            onResult(PromptOutcome(false, Permissions.Scope.ONCE))
        }
    }

    private var promptTicket: AwakeLease.Ticket<Access.Permit>? = null

    // true once no approval window is left. the reference stays until then, so that it can be
    // tried again (see settlePrompt).
    private fun removePrompt(): Boolean {
        val v = overlayView ?: return true
        cancelPrompt = null
        v.keepScreenOn = false
        KeepAwake.finish(promptTicket, false)
        promptTicket = null
        KeepAwake.refresh()
        // at once, since promptsUp says right after this that it is gone.
        try {
            getSystemService(WindowManager::class.java)?.removeViewImmediate(v)
        } catch (e: RuntimeException) {
            android.util.Log.w("PhoneMCP", "approval window not removed: ${e.javaClass.simpleName}")
        }
        // a view has a parent from when its window is added, and is attached until it is gone.
        if (v.parent != null || v.isAttachedToWindow) return false
        overlayView = null
        return true
    }

    // Main thread only, except for the identity read by command workers.
    private var badge: TextView? = null
    @Volatile private var badgeId = -1
    private var nextLabel = ""
    private var labelDue = 0L
    private val updateLabel = Runnable {
        if (badge?.text != nextLabel) badge?.text = nextLabel
        labelDue = SystemClock.uptimeMillis() + 500
    }


    internal fun hideBadge() {
        overlayView?.keepScreenOn = false
        val view = badge ?: return
        mainHandler.removeCallbacks(updateLabel)
        view.keepScreenOn = false
        try {
            badge = null
            getSystemService(WindowManager::class.java)?.removeViewImmediate(view)
        } catch (_: RuntimeException) {
            view.visibility = View.GONE
        } finally {
            badgeId = -1
        }
    }

    internal fun showBadge(state: String): Boolean {
        // The modal card already identifies Phone MCP and asks for approval.
        // Never stack another window on top of its controls.
        overlayView?.let {
            hideBadge()
            it.keepScreenOn = true
            return true
        }
        val label = "Phone MCP · $state"
        if (badge?.visibility == View.GONE) hideBadge()
        badge?.let {
            nextLabel = label
            mainHandler.removeCallbacks(updateLabel)
            mainHandler.postAtTime(updateLabel, labelDue)
            return it.visibility == View.VISIBLE
        }
        val wm = getSystemService(WindowManager::class.java) ?: return false
        val view = object : TextView(this) {
            override fun onAttachedToWindow() {
                super.onAttachedToWindow()
                if (badge !== this) return
                badgeId = runCatching { createAccessibilityNodeInfo().windowId }.getOrDefault(-1)
                if (badgeId < 0) failed()
                else KeepAwake.windowAttached(this@MimicService, badgeId)
            }

            private fun failed() {
                keepScreenOn = false
                visibility = View.GONE
                KeepAwake.windowLost(this@MimicService)
                mainHandler.post { if (badge === this) hideBadge() }
            }

            override fun onDetachedFromWindow() {
                super.onDetachedFromWindow()
                if (badge === this) failed()
            }
        }.apply {
            text = label
            textSize = 13f
            setSingleLine()
            setTextColor(android.graphics.Color.WHITE)
            val pad = (4 * resources.displayMetrics.density).toInt()
            setPadding(2 * pad, pad, 2 * pad, pad)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xF0243545.toInt())
                cornerRadius = pad * 3f
            }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            keepScreenOn = true // ViewRoot applies FLAG_KEEP_SCREEN_ON while visible.
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP or Gravity.END }
        return try {
            badge = view
            wm.addView(view, lp)
            labelDue = SystemClock.uptimeMillis() + 500
            true
        } catch (_: RuntimeException) {
            hideBadge()
            false
        }
    }

    // TalkBack can focus our controls while the app stays in front.
    private fun appRoot(): AccessibilityNodeInfo? {
        val active = rootInActiveWindow ?: return null
        val shown = windows
        val window = shown.singleOrNull { it.id == active.windowId } ?: return null
        val policy = windowPolicy()
        if (!policy.indicator(window) && window.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) return active
        return policy.underlying(shown)?.root
    }

    private fun windowPolicy() = WindowPolicy(badgeId, controls.id, promptId)

    private fun indicator(window: AccessibilityWindowInfo) = windowPolicy().indicator(window)

    private fun appWindows() = windows.filterNot { indicator(it) }

    // all that a gesture goes by, topmost first: the session controls too, since they take
    // touches and can grow. the badge takes none.
    private fun touchWindows() = windows.filter { isControls(it) || !indicator(it) }.sortedByDescending { it.layer }

    private fun isControls(window: AccessibilityWindowInfo) = windowPolicy().kind(window) == WindowPolicy.Kind.CONTROLS

    // ---- what may be read and acted on ----
    // each read and act below checks for itself, right before it, since the screen can change
    // at any time after a command was admitted. refusals are thrown (Blocklist.Refused). app is
    // always the one that the command was authorized for: it has to be the one in front.

    // what android remembers for us may be a moment old. before android 13 there is no way
    // to ask again, only events that keep it up to date.
    private fun forgetScreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) clearCache()
    }

    // the root of every window on screen, not only the active one: in split screen, or behind
    // a picture-in-picture window, a blocked app can be seen and touched without being active.
    // refused if any of them is blocked, if app is not in front, or if android does not tell
    // all of it: no windows, an app's window with nothing known about it, or an active window
    // that is not among them. other windows without a root (some system overlays never have
    // one) are excluded from gesture paths.
    private fun allowedRoots(app: String, input: Boolean = false): List<AccessibilityNodeInfo> {
        val deadline = System.currentTimeMillis() + Defaults.SCREEN_KNOWN_MS
        while (true) {
            Sessions.checkExecution()
            forgetScreen()
            val active = appRoot()
            val shown = appWindows()
            val byWindow = shown.map { it.type to it.root }
            val roots = (listOfNotNull(active) + byWindow.mapNotNull { it.second }).distinct()
            if (roots.any { Blocklist.blocks(this, it.packageName?.toString()) }) throw Blocklist.Refused(Blocklist.ERROR)
            var unidentified = false
            if (input) {
                val policy = windowPolicy()
                shown.forEachIndexed { index, window ->
                    val owner = byWindow[index].second?.packageName?.toString()
                    when (policy.input(window, owner, packageName)) {
                        WindowPolicy.Input.OWN -> throw Blocklist.Refused(Blocklist.OWN_ERROR)
                        WindowPolicy.Input.UNKNOWN -> unidentified = true
                        WindowPolicy.Input.AVOID, WindowPolicy.Input.KNOWN -> Unit
                    }
                }
            }
            val front = active?.packageName?.toString()
            val unknown = front == null || shown.none { it.id == active?.windowId } ||
                byWindow.any { (type, root) -> type == AccessibilityWindowInfo.TYPE_APPLICATION && root?.packageName == null }
            if (!unknown && !unidentified) {
                if (front != app) throw Blocklist.Refused(Blocklist.FRONT_ERROR)
                // whoever may read mimic's own screen may still not read a prompt.
                val activity = shown.any { it.id == active?.windowId && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                if (app == packageName && (promptUp() || !activity)) throw Blocklist.Refused(Blocklist.OWN_ERROR)
                return roots
            }
            if (System.currentTimeMillis() >= deadline) throw Blocklist.Refused(Blocklist.UNKNOWN_ERROR)
            Thread.sleep(Defaults.SCREEN_POLL_MS)
        }
    }

    // Refuse known protected targets before asking, and check again at use.
    internal fun preflight(app: String, action: String, get: (String) -> String?): NodeTree.Control? {
        if (app == packageName) throw Blocklist.Refused(Blocklist.OWN_ERROR)
        when {
            action == Cmd.SCREENSHOT -> requireCapturable(app)
            action == Cmd.SET_TEXT || action == Cmd.CLICK && (get(Extras.BY) ?: "coords") != "coords" -> {
                check(promptTurn.isHeldByCurrentThread)
                if (action == Cmd.CLICK && get(Extras.QUERY).isNullOrEmpty())
                    throw Blocklist.Refused(Blocklist.VERIFY_ERROR)
                val node = if (get(Extras.QUERY).isNullOrEmpty()) focusedInput(app)
                    else NodeTree.firstMatch(activeRoot(app), ViewConfig.from(get))
                if (node == null) throw Blocklist.Refused(Blocklist.VERIFY_ERROR)
                if (action == Cmd.CLICK) {
                    requireClick(app, node)
                    val target = clickable(node)
                    requireClick(app, target)
                    return NodeTree.control(node, target)
                }
                requireFresh(node)
                return NodeTree.control(node)
            }
            action in setOf(Cmd.CLICK, Cmd.TAP, Cmd.LONG_PRESS, Cmd.SWIPE) -> {
                val x = get(Extras.X)?.trim()?.toIntOrNull() ?: return null
                val y = get(Extras.Y)?.trim()?.toIntOrNull() ?: return null
                requireGesture(app, x, y, get(Extras.X2)?.trim()?.toIntOrNull() ?: x,
                    get(Extras.Y2)?.trim()?.toIntOrNull() ?: y, action != Cmd.SWIPE)
            }
        }
        return null
    }

    fun requireAllowed(app: String) {
        allowedRoots(app)
    }

    private fun isOwn(root: AccessibilityNodeInfo): Boolean = root.packageName?.toString() == packageName

    // a prompt, and not mimic's activity: both are of mimic's package. a prompt is an overlay,
    // of either kind, and android may still have it in front for a moment after it is gone. if
    // android does not say what window it is, it may be one.
    private fun isPrompt(root: AccessibilityNodeInfo): Boolean =
        isOwn(root) && root.window?.type != AccessibilityWindowInfo.TYPE_APPLICATION

    // Node actions go directly to the authorized foreground tree and global
    // navigation has no hit target. Both still require the global checks below.
    // for input. mimic's own screen is for the user alone, or a client could take apps off the
    // blocklist there, or answer a prompt.
    internal fun requireTouchable(app: String): List<AccessibilityNodeInfo> {
        val roots = allowedRoots(app, input = true)
        if (promptUp() || roots.any { isOwn(it) }) throw Blocklist.Refused(Blocklist.OWN_ERROR)
        return roots
    }

    // for a gesture, by the windows it touches. android gives all of it to the window that it
    // starts in, whatever comes up meanwhile, so that one has to be known, and of no other
    // app. android's own windows (the bars, the shade) and the keyboard come with any app.
    // press: it may be a tap or a long press, which a scroll never is. returns the windows that
    // it went by.
    private fun requireGesture(app: String, x1: Int, y1: Int, x2: Int, y2: Int, press: Boolean): List<Shown> {
        val roots = requireTouchable(app)
        // where the controls are by their own layout, and by what android has on screen.
        val all = touchWindows()
        // span uses exclusive right/bottom edges. Reject overflow before adding one.
        if (maxOf(x1, x2) == Int.MAX_VALUE || maxOf(y1, y2) == Int.MAX_VALUE)
            throw Blocklist.Refused(Blocklist.UNKNOWN_ERROR)
        val touched = span(x1, y1, x2, y2)
        val snapshot = all.map { seen(it) }
        if (controls.overlaps(touched) || snapshot.any { it.controls && Rect.intersects(it.bounds, touched) })
            throw Blocklist.Refused(Blocklist.OWN_ERROR)
        val policy = windowPolicy()
        for (window in snapshot) {
            if (window.controls) continue
            if (window.input == WindowPolicy.Input.OWN) throw Blocklist.Refused(Blocklist.OWN_ERROR)
            if (!policy.permits(window.input, window.bounds, touched)) throw Blocklist.Refused(Blocklist.UNKNOWN_ERROR)
        }
        val shown = all.filterNot { isControls(it) }
        val first = shown.firstOrNull { holds(it, x1, y1) } ?: throw Blocklist.Refused(Blocklist.UNKNOWN_ERROR)
        val root = first.root
        var pastes = false
        if (first.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
            if (root == null) throw Blocklist.Refused(Blocklist.UNKNOWN_ERROR)
            val owner = root.packageName?.toString() ?: throw Blocklist.Refused(Blocklist.UNKNOWN_ERROR)
            if (Blocklist.blocks(this, owner)) throw Blocklist.Refused(Blocklist.ERROR)
            if (owner == packageName) throw Blocklist.Refused(Blocklist.OWN_ERROR)
            val system = first.type != AccessibilityWindowInfo.TYPE_APPLICATION && owner in SYSTEM_OWNERS
            if (owner != app && !system) throw Blocklist.Refused(Blocklist.OTHER_ERROR)
            val names = NodeTree.namesAt(root, x1, y1)
            requireNotOpening(owner, names)
            pastes = isPaste(names)
        }
        // pressing a password field brings up "paste", and dragged text is dropped where the
        // finger lifts.
        val last = shown.firstOrNull { holds(it, x2, y2) }?.root
        if (press && ((root != null && NodeTree.secretAt(root, x1, y1)) || (last != null && NodeTree.secretAt(last, x2, y2))))
            throw Blocklist.Refused(Blocklist.PASSWORD_ERROR)
        val onKeyboard = shown.any { w ->
            w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
                Rect.intersects(Rect().also { w.getBoundsInScreen(it) }, touched)
        }
        if ((onKeyboard || pastes) && typesPassword(roots)) throw Blocklist.Refused(Blocklist.PASSWORD_ERROR)
        return snapshot
    }

    // A window can lose its root without moving. Compare the decision too.
    private data class Shown(
        val id: Int, val layer: Int, val bounds: Rect, val controls: Boolean, val input: WindowPolicy.Input,
    )

    private fun seen(window: AccessibilityWindowInfo) = Shown(
        window.id, window.layer, Rect().also { window.getBoundsInScreen(it) }, isControls(window),
        windowPolicy().input(window, window.root?.packageName?.toString(), packageName),
    )

    // the last step before a gesture is dispatched, with screen held until it has ended. the
    // checks in requireGesture take a while, so what they went by is looked at once more: the
    // app in front, and every window. if a window came, went, or moved, all is checked again.
    // meanwhile is for tests: it runs between the checks and that last look.
    private fun requireSteady(
        app: String, x1: Int, y1: Int, x2: Int, y2: Int, press: Boolean, meanwhile: () -> Unit = {},
    ) {
        check(screen.isHeldByCurrentThread) { "a prompt could come up" }
        if (promptUp()) throw Blocklist.Refused(Blocklist.OWN_ERROR)
        for (i in 1..Defaults.GESTURE_TRIES) {
            val before = requireGesture(app, x1, y1, x2, y2, press)
            meanwhile()
            requireTouchable(app)
            if (touchWindows().map { seen(it) } == before) return
        }
        throw Blocklist.Refused(Blocklist.MOVING_ERROR)
    }

    // for a click on a node, which needs no gesture: it reaches a key on the keyboard, or
    // "paste", just as well.
    private fun requireClick(app: String, node: AccessibilityNodeInfo) {
        val roots = requireTouchable(app)
        requireFresh(node)
        val names = NodeTree.namesAround(node)
        requireNotOpening(node.packageName?.toString() ?: throw Blocklist.Refused(Blocklist.UNKNOWN_ERROR), names)
        val onKeyboard = windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && it.id == node.windowId }
        if ((onKeyboard || isPaste(names)) && typesPassword(roots)) throw Blocklist.Refused(Blocklist.PASSWORD_ERROR)
    }

    // the node as it is now: it may have become a password field since it was found. if
    // android no longer has it, nothing is known about it.
    private fun requireFresh(node: AccessibilityNodeInfo) {
        if (!node.refresh()) throw Blocklist.Refused(Blocklist.GONE_ERROR)
        if (NodeTree.secret(node)) throw Blocklist.Refused(Blocklist.PASSWORD_ERROR)
        // Direct node actions cannot hit an intervening overlay. The target
        // itself must belong to a known window, never an excluded overlay.
        val target = windows.singleOrNull { it.id == node.windowId } ?: throw Blocklist.Refused(Blocklist.GONE_ERROR)
        when (windowPolicy().input(target, target.root?.packageName?.toString(), packageName)) {
            WindowPolicy.Input.OWN -> throw Blocklist.Refused(Blocklist.OWN_ERROR)
            WindowPolicy.Input.KNOWN -> Unit
            else -> throw Blocklist.Refused(Blocklist.UNKNOWN_ERROR)
        }
    }

    // whether what is typed or pasted now may go into a password field. if no text field says
    // that it has the focus, any password field on screen may have it.
    private fun typesPassword(roots: List<AccessibilityNodeInfo>): Boolean {
        val focused = roots.mapNotNull { it.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }
        if (focused.any { !it.refresh() || NodeTree.secret(it) }) return true
        return focused.none { it.isEditable } && roots.any { NodeTree.showsSecret(it) }
    }

    // android's own word for it, in the user's language, as the text menu has it.
    private fun isPaste(names: List<String>): Boolean {
        val paste = getString(android.R.string.paste)
        return names.any { it.contains(paste, ignoreCase = true) }
    }

    // a launcher icon, a card in recents, or a notification opens an app with no launch of
    // ours. which one is only known by the name on it.
    private fun requireNotOpening(owner: String, names: List<String>) {
        if (opensApps(owner) && Blocklist.named(this, names)) throw Blocklist.Refused(Blocklist.ERROR)
    }

    private fun opensApps(pkg: String): Boolean = pkg in APP_OPENERS ||
        packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
            .any { it.activityInfo.packageName == pkg }

    private fun holds(window: AccessibilityWindowInfo, x: Int, y: Int): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            Region().also { window.getRegionInScreen(it) }.contains(x, y)
        else Rect().also { window.getBoundsInScreen(it) }.contains(x, y)

    // returns which windows are on screen, to tell whether that changed.
    private fun requireCapturable(app: String): List<Int> {
        if (allowedRoots(app).any { NodeTree.showsSecret(it) }) throw Blocklist.Refused(Blocklist.PASSWORD_ERROR)
        return appWindows().map { it.id }
    }

    // an answered prompt stays on screen for a moment, and would count as our own screen. then
    // it takes android another moment to say which app is in front again. that may be mimic.
    fun awaitPromptGone(): Boolean {
        return SessionPolicy.awaitClearance(SystemClock::uptimeMillis, Thread::sleep) {
            forgetScreen()
            val front = appRoot()
            !promptUp() && front?.packageName != null && !isPrompt(front) && appWindows().none { overlaid(it) }
        }
    }

    private fun overlaid(window: AccessibilityWindowInfo): Boolean =
        windowPolicy().kind(window) == WindowPolicy.Kind.PROMPT ||
            window.type != AccessibilityWindowInfo.TYPE_APPLICATION && window.root?.let { isOwn(it) } == true

    // ---- view ----

    // only the name, to compare: this checks nothing.
    // Worker only. A window transition can briefly expose the system overlay.
    fun settledForeground(): String? {
        repeat(3) {
            val front = foregroundPackage()
            if (front != null && front != "com.android.systemui") return front
            Thread.sleep(60)
            forgetScreen()
        }
        return foregroundPackage()
    }

    fun foregroundPackage(): String? = appRoot()?.packageName?.toString()

    // the app in front, to authorize against. it may be a blocked one: check before naming it.
    // refused while a prompt is up, whatever is in front: a prompt would pass for mimic itself,
    // and the user would be asked about, or a grant would cover, a screen nobody meant. looked
    // at again once the root is read, since a prompt counts as up before it can be in front.
    fun front(): String {
        val deadline = System.currentTimeMillis() + Defaults.SCREEN_KNOWN_MS
        while (true) {
            forgetScreen()
            val root = appRoot()
            if (promptUp()) throw Blocklist.Refused(Blocklist.OWN_ERROR)
            val name = root?.packageName?.toString()
            if (root != null && name != null && !isPrompt(root) &&
                (name != "com.android.systemui" || System.currentTimeMillis() >= deadline)) return name
            if (System.currentTimeMillis() >= deadline) throw Blocklist.Refused(Blocklist.UNKNOWN_ERROR)
            Thread.sleep(Defaults.SCREEN_POLL_MS)
        }
    }

    // all that is read later through this root is from the same window, so of the same app.
    fun activeRoot(app: String): AccessibilityNodeInfo {
        requireAllowed(app)
        val root = appRoot() ?: throw Blocklist.Refused(Blocklist.UNKNOWN_ERROR)
        // another window may have become active since.
        val front = root.packageName?.toString()
        if (Blocklist.blocks(this, front)) throw Blocklist.Refused(Blocklist.ERROR)
        if (front != app) throw Blocklist.Refused(Blocklist.FRONT_ERROR)
        // the root may be a prompt's by now: see front.
        if (app == packageName && (promptUp() || isPrompt(root))) throw Blocklist.Refused(Blocklist.OWN_ERROR)
        return root
    }

    // the node holding input focus -- the target when set-text is called without a
    // query, so text lands in whatever field is currently active.
    fun focusedInput(app: String): AccessibilityNodeInfo? =
        activeRoot(app).findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

    // ---- interact ----

    // endBy (SystemClock.uptimeMillis), here and below: a gesture that might not have ended by
    // then is not dispatched, and this is thrown. that says nothing about gestures before it.
    class OutOfTime : RuntimeException(
        "too little time is left for a gesture of this duration; run it again, with a shorter one, or use http",
    )

    fun tap(app: String, x: Int, y: Int, durationMs: Long, endBy: Long = Defaults.NO_DEADLINE): Boolean =
        swipe(app, x, y, x, y, durationMs, endBy)

    fun longPress(app: String, x: Int, y: Int, durationMs: Long, endBy: Long = Defaults.NO_DEADLINE): Boolean =
        swipe(app, x, y, x, y, durationMs, endBy)

    // meanwhile: see requireSteady.
    fun swipe(
        app: String, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long, endBy: Long = Defaults.NO_DEADLINE,
        meanwhile: () -> Unit = {},
    ): Boolean {
        require(durationMs <= Defaults.GESTURE_MAX_MS) { "duration is at most ${Defaults.GESTURE_MAX_MS} ms" }
        val lasts = durationMs.coerceAtLeast(1)
        val stroke = GestureDescription.StrokeDescription(linePath(x1, y1, x2, y2), 0, lasts)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return withScreen(lasts, endBy) {
            requireSteady(app, x1, y1, x2, y2, press = true, meanwhile)
            dispatchSync(gesture, endOf(lasts, endBy))
        }
    }

    // the real size of the default display in pixels (width, height), used to
    // derive scroll endpoints so a caller need not know the device resolution.
    fun screenSize(): Pair<Int, Int> =
        resources.displayMetrics.let { it.widthPixels to it.heightPixels }

    // scroll one step by dragging across the middle of the screen. the drag spans
    // SCROLL_FRACTION of the screen, centered, so it avoids the edge gestures and
    // stays under one viewport (consecutive scrolls overlap, no row is skipped).
    // `direction` names the content reveal: "down" reveals lower content (the
    // finger moves up), "right" reveals content further right (the finger moves
    // left). the entire drag stays below the session controls
    // (see SessionPolicy.scrollPath). it ends with a brief hold so the finger lifts at ~zero velocity and
    // the list does not fling past content. returns false for an unknown direction.
    // lift is for tests: it dispatches the hold, which lifts the finger.
    fun scroll(
        app: String, direction: String, durationMs: Long, endBy: Long = Defaults.NO_DEADLINE,
        lift: (GestureDescription, GestureResultCallback) -> Boolean = send,
    ): Boolean {
        val (w, h) = screenSize()
        // with screen held (dragHold takes it again), so that the session controls, which the
        // drag must avoid, stay as they are from here on.
        return withScreen(durationMs.coerceAtLeast(1) + Defaults.SCROLL_HOLD_MS, endBy) {
            val path = SessionPolicy.scrollPath(direction, w, h, controls.bottom())
            if (path == null) false
            else dragHold(app, path[0], path[1], path[2], path[3], durationMs, endBy, lift)
        }
    }

    // a drag that ends by holding the finger still at the destination, so the
    // touch is released at ~zero velocity and the underlying list does not fling.
    // the content then moves exactly the dragged distance, which is what keeps a
    // scroll-until-found from skipping a row between steps. implemented as a
    // continued stroke: the move, then a same-point hold that finally lifts.
    private fun dragHold(
        app: String, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long, endBy: Long,
        lift: (GestureDescription, GestureResultCallback) -> Boolean,
    ): Boolean {
        val lasts = durationMs.coerceAtLeast(1)
        val move = GestureDescription.StrokeDescription(linePath(x1, y1, x2, y2), 0, lasts, true)
        val hold = move.continueStroke(linePath(x2, y2, x2, y2), 0, Defaults.SCROLL_HOLD_MS, false)
        // not checked again before the hold: that only lifts the finger, which it must, and
        // goes to the window that the drag started in. an interrupt does not come between them.
        // from the move on, the gesture counts as unended until the hold has ended: so it does
        // when screen is let go, if the hold could not be dispatched. the hold is tried also if
        // android has not said how the move went. both share one margin.
        return withScreen(lasts + Defaults.SCROLL_HOLD_MS, endBy) {
            requireSteady(app, x1, y1, x2, y2, press = false)
            val end = endOf(lasts + Defaults.SCROLL_HOLD_MS, endBy)
            val moved = dispatchSync(
                GestureDescription.Builder().addStroke(move).build(), end - Defaults.SCROLL_HOLD_MS, lifts = false)
            if (!moved && !gestureUnended()) false
            else dispatchSync(GestureDescription.Builder().addStroke(hold).build(), end, send = lift) && moved
        }
    }

    // back and recents may bring up a blocked app. which one comes is not known before.
    fun globalNav(app: String, nav: String): Boolean {
        val action = when (nav) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            else -> return false
        }
        requireTouchable(app)
        Sessions.checkExecution()
        return performGlobalAction(action)
    }

    private fun clickable(node: AccessibilityNodeInfo): AccessibilityNodeInfo =
        generateSequence(node) { it.parent }.take(128).firstOrNull { it.isClickable }
            ?: throw Blocklist.Refused(Blocklist.VERIFY_ERROR)

    fun clickNode(app: String, node: AccessibilityNodeInfo, endBy: Long = Defaults.NO_DEADLINE): Boolean {
        requireClick(app, node)
        val n = clickable(node)
        requireClick(app, n)
        requireFresh(node)
        if (!n.isClickable || clickable(node) != n) throw Blocklist.Refused(Blocklist.CHANGED_ERROR)
        Sessions.checkExecution()
        if (SystemClock.uptimeMillis() >= endBy) throw OutOfTime()
        Sessions.verify(node, n)
        return n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    fun setNodeText(app: String, node: AccessibilityNodeInfo, text: String): Boolean {
        if (NodeTree.secret(node)) throw Blocklist.Refused(Blocklist.PASSWORD_ERROR)
        requireTouchable(app)
        requireFresh(node)
        Sessions.verify(node)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        Sessions.checkExecution()
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    // ---- screenshot ----

    // capture the default display and encode it. blocks (off the main thread) for
    // the framework callback. the system rate-limits this to about one per second.
    // requires android:canTakeScreenshot in the service config (api 30+).
    //
    // taking it is not instant, so what came on screen meanwhile may be in it. it counts only
    // if the screen may be captured before and after, with the same windows, and android told
    // of no change to any between: that shows what came and went again. a change that is not
    // one of windows, or that android tells of too late, is not noticed.
    fun captureScreenshot(app: String, format: String, quality: Int, scale: Double): ByteArray? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        for (i in 1..Defaults.SCREENSHOT_TRIES) {
            val changes = windowChanges.get()
            val before = requireCapturable(app)
            val shot = shoot(format, quality, scale)
            Thread.sleep(Defaults.SCREEN_EVENTS_MS)
            val after = requireCapturable(app)
            if (shot == null) return null
            if (after == before && windowChanges.get() == changes) return shot
            if (i < Defaults.SCREENSHOT_TRIES) Thread.sleep(Defaults.SCREENSHOT_RETRY_MS)
        }
        throw Blocklist.Refused(Blocklist.UNSTEADY_ERROR)
    }

    @SuppressLint("NewApi")
    private fun shoot(format: String, quality: Int, scale: Double): ByteArray? {
        val latch = CountDownLatch(1)
        val result = AtomicReference<ByteArray?>(null)
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(screenshot: ScreenshotResult) {
                try {
                    result.set(encode(screenshot, format, quality, scale))
                } finally {
                    latch.countDown()
                }
            }
            override fun onFailure(errorCode: Int) {
                latch.countDown()
            }
        })
        latch.await(Defaults.SCREENSHOT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        return result.get()
    }

    @SuppressLint("NewApi")
    private fun encode(shot: ScreenshotResult, format: String, quality: Int, scale: Double): ByteArray? {
        val buffer = shot.hardwareBuffer
        try {
            val hw = Bitmap.wrapHardwareBuffer(buffer, shot.colorSpace) ?: return null
            // hardware bitmaps cannot be read for compression; copy to software first.
            var bmp = hw.copy(Bitmap.Config.ARGB_8888, false)
            hw.recycle()
            if (scale in 0.05..0.999) {
                val w = (bmp.width * scale).toInt().coerceAtLeast(1)
                val h = (bmp.height * scale).toInt().coerceAtLeast(1)
                bmp = Bitmap.createScaledBitmap(bmp, w, h, true)
            }
            val out = ByteArrayOutputStream()
            val fmt = if (format == "jpeg" || format == "jpg") Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG
            bmp.compress(fmt, quality.coerceIn(1, 100), out)
            bmp.recycle()
            return out.toByteArray()
        } finally {
            buffer.close()
        }
    }

    // ---- gesture plumbing ----

    private fun linePath(x1: Int, y1: Int, x2: Int, y2: Int): Path = Path().apply {
        moveTo(x1.toFloat(), y1.toFloat())
        lineTo(x2.toFloat(), y2.toFloat())
    }

    private fun span(x1: Int, y1: Int, x2: Int, y2: Int): Rect =
        Rect(minOf(x1, x2), minOf(y1, y2), maxOf(x1, x2) + 1, maxOf(y1, y2) + 1)

    // by when android should have said that a gesture has ended which lasts so long and is
    // dispatched now. refused if that is after endBy.
    private fun endOf(lastsMs: Long, endBy: Long): Long {
        val end = SystemClock.uptimeMillis() + lastsMs + Defaults.GESTURE_MARGIN_MS
        if (end > endBy) throw OutOfTime()
        return end
    }

    // run a gesture, from its checks to its end, with screen held. the wait for that is short,
    // leaves enough time for the gesture, and is ended by an interrupt: nothing has been
    // dispatched yet. the checks take time too, so endOf is asked again after them.
    private fun <T> withScreen(lastsMs: Long, endBy: Long, block: () -> T): T {
        val spareMs = endBy - endOf(lastsMs, endBy)
        // if endBy cut the wait short, it is the time that ran out.
        if (!screen.tryLock(minOf(Defaults.GESTURE_WAIT_MS, spareMs), TimeUnit.MILLISECONDS))
            throw if (spareMs < Defaults.GESTURE_WAIT_MS) OutOfTime() else Blocklist.Refused(Blocklist.GESTURE_ERROR)
        try {
            return block()
        } finally {
            screen.unlock()
        }
    }

    private val send = { gesture: GestureDescription, callback: GestureResultCallback ->
        dispatchGesture(gesture, callback, null)
    }

    // dispatch a gesture, and block until android says that it was completed or cancelled, or
    // until the deadline (see endOf). the caller is not on the main thread, so the result
    // callback there can fire and release the latch (no deadlock).
    // lifts: the finger is up once it is completed. it is not if the gesture is to be
    // continued: then only cancelling lifts it.
    // unless the finger is known to be up, it counts as unended: this returns, but no prompt
    // comes up until android does say so, a later gesture has ended (android cancels the
    // earlier one for it), or the service is gone. a gesture that could not be dispatched
    // changes nothing about an earlier one.
    private fun dispatchSync(
        gesture: GestureDescription, deadline: Long, lifts: Boolean = true,
        send: (GestureDescription, GestureResultCallback) -> Boolean = this.send,
    ): Boolean {
        check(screen.isHeldByCurrentThread) { "a prompt could come up" }
        val latch = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        val lifted = { latch.countDown(); unended.compareAndSet(latch, null) }
        if (unended.get() == null) Sessions.checkExecution()
        val started = send(gesture, object : GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) { ok.set(true); if (lifts) lifted() else latch.countDown() }
            override fun onCancelled(d: GestureDescription?) { lifted() }
        })
        if (!started) return false
        awaitEnd(latch, deadline)
        unended.set(latch)
        // either may have happened before that, and will not happen again.
        val up = latch.count == 0L && (lifts || !ok.get())
        if (up || instance !== this) unended.compareAndSet(latch, null)
        return ok.get()
    }

    // whether it ended in time. an interrupt (the request was revoked) does not end the
    // gesture, so it does not end the wait either: it is kept for whatever blocks next.
    private fun awaitEnd(latch: CountDownLatch, deadline: Long): Boolean {
        var interrupted = false
        try {
            while (true) {
                try {
                    return latch.await(deadline - SystemClock.uptimeMillis(), TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }
}
