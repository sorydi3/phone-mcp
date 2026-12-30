package com.khimaros.mimic

import android.graphics.Rect
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

// Separate from the non-interactive keep-awake indicator. Never move a
// touchable window under an injected finger. The service reserves its strip.
internal class SessionControls(private val host: MimicService) : Runnable {
    private fun dp(value: Int) = (value * host.resources.displayMetrics.density + 0.5f).toInt()
    private val handler = Handler(Looper.getMainLooper())
    private val wm = host.getSystemService(WindowManager::class.java)
    private var displayed: Sessions.Badge? = null
    private val label = TextView(host).apply {
        textSize = 15f
        setTextColor(Color.WHITE)
        setPadding(dp(14), dp(6), dp(14), dp(6))
        gravity = Gravity.CENTER
    }
    private val actions = LinearLayout(host)
    private val extra = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
    private val window = object : ScrollView(host) {
        // Before the window is first shown, so android never lists it unidentified.
        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            identify()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maxHeight = resources.displayMetrics.heightPixels / 2
            super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST))
        }
    }.apply {
        background = android.graphics.drawable.GradientDrawable().apply {
            setColor(0xff003D39.toInt())
            cornerRadius = dp(18).toFloat()
        }
        setPadding(dp(6), dp(4), dp(6), dp(6))
        addView(LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            addView(actions)
            addView(label)
            addView(extra)
        })
    }
    // The window's accessibility id. Kept after removal, since android's list of windows may
    // be a moment old. Android does not give an id to another window later.
    @Volatile var id = -1
        private set

    private fun identify() {
        id = runCatching { window.createAccessibilityNodeInfo().windowId }.getOrDefault(-1)
    }

    @Volatile private var bounds: Rect? = null
    // Set from when the window is added or may change size until it is laid out.
    @Volatile private var settling: java.util.concurrent.CountDownLatch? = null

    // Gesture checks run off the UI thread. Wait for actual screen coordinates.
    private fun settled(): Rect? {
        if (settling?.await(500, java.util.concurrent.TimeUnit.MILLISECONDS) == false)
            throw Blocklist.Refused(Blocklist.UNKNOWN_ERROR)
        return bounds
    }

    fun covers(x: Int, y: Int): Boolean = settled()?.contains(x, y) == true

    // How far down the screen the controls reach, 0 if they are not shown.
    fun bottom(): Int = settled()?.bottom ?: 0

    private fun unsettle() {
        if (settling == null) settling = java.util.concurrent.CountDownLatch(1)
    }

    private fun laidOut(rect: Rect?) {
        bounds = rect
        settling?.countDown()
        settling = null
    }

    // Any change that can resize the shown window. Never during a gesture, and the next one
    // waits for the new layout. False: a gesture is under way, and nothing was changed.
    private fun reshape(change: () -> Unit): Boolean = host.betweenGestures {
        unsettle()
        change()
        window.requestLayout() // Also if nothing resized, so that the layout listener runs.
    }

    private fun toggleExtra() {
        if (window.parent == null) return
        if (!reshape { extra.visibility = if (extra.visibility == View.VISIBLE) View.GONE else View.VISIBLE })
            handler.postDelayed({ toggleExtra() }, RETRY_MS)
    }

    private fun updateBounds() {
        if (!window.isAttachedToWindow || window.width == 0 || window.height == 0) return
        val location = IntArray(2)
        window.getLocationOnScreen(location)
        laidOut(Rect(location[0], location[1], location[0] + window.width, location[1] + window.height))
    }

    private fun button(title: String, description: String, row: LinearLayout = actions, action: () -> Unit): Button =
        Button(host).apply {
            text = title
            contentDescription = description
            isAllCaps = false
            minimumHeight = (48 * resources.displayMetrics.density + 0.5f).toInt()
            minimumWidth = minimumHeight
            stateListAnimator = null
            setTextColor(Color.WHITE)
            setBackgroundColor(0xff075F58.toInt())
            filterTouchesWhenObscured = true
            setOnClickListener { action() }
            setPadding(dp(4), dp(4), dp(4), dp(4))
            setSingleLine(false)
            row.addView(this, if (row === actions) LinearLayout.LayoutParams(0, -2, 1f)
                else LinearLayout.LayoutParams(-1, -2))
        }

    private val pause = button("Pause", "Pause requests") {
        if (displayed?.paused == true) host.resumeSession() else Sessions.pause()
        refresh()
    }

    init {
        window.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateBounds() }
        button("Stop", "Stop this assistant, remove allows and keep denials") {
            displayed?.let { Sessions.stop(host, it.client) }
            refresh()
        }
        // Always in sight and one tap away. The short title fits four buttons in a row.
        button("Turn off", "Turn off all access for every assistant") {
            AppState.setAllSurfaces(host, false)
            refresh()
        }.setBackgroundColor(0xff982433.toInt())
        button("More", "More session controls") { toggleExtra() }
        button("Back", "Back and pause. Unsaved changes may be lost", extra) {
            val front = host.foregroundPackage()
            if (front != null && front == displayed?.app && front != host.packageName && !host.promptUp()) {
                Sessions.pause()
                host.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                refresh()
            }
        }
    }

    fun refresh() {
        handler.removeCallbacks(this)
        handler.post(this)
    }

    private fun schedule(state: Sessions.Badge) {
        if (host.promptUp() || !KeepAwake.unlocked()) return
        val delay = when {
            window.parent == null -> 1000L
            state.seconds != null -> ((state.seconds - 1) % 60 + 1) * 1000L
            state.paused -> return
            else -> Sessions.idleRemaining()
        }
        handler.postDelayed(this, delay)
    }

    private var displayedFront: String? = null
    private var uncertainSince: Long? = null

    override fun run() {
        val unlocked = KeepAwake.unlocked() && Access.exclusive { KeepAwake.interactive() }
        val active = Sessions.active()
        val front = if (active) host.foregroundPackage() else null
        if (active && unlocked && !host.promptUp() && (front == null || front == "com.android.systemui")) {
            val now = android.os.SystemClock.uptimeMillis()
            val since = uncertainSince ?: now.also { uncertainSince = it }
            if (now - since < 180) {
                handler.postDelayed(this, 60)
                return
            }
        } else uncertainSince = null
        val state = if (active) Sessions.badge(front, unlocked, host.promptUp()) else null
        if ((state?.paused == true || !unlocked) && host.promptUp()) host.interruptPrompt()
        if (state == null || !unlocked || host.promptUp() || front == host.packageName) {
            hide()
        } else {
            val shown = window.parent != null
            if (displayed == state && displayedFront == front && shown) {
                schedule(state)
                return
            }
            val status = when {
                front == null || front == "com.android.systemui" -> "Waiting · …"
                Blocklist.blocks(host, front) -> "Blocked · ⊘"
                state.paused -> "Paused · Ⅱ"
                else -> "Active · ●"
            }
            val expiry = state.seconds?.let { "${(it + 59) / 60} min left" } ?: "ask each time"
            val client = if (state.name.isBlank() || state.name == state.client) state.client else "${state.name} (${state.client})"
            val app = host.appName(state.app).substringBefore(" (")
            val draw = {
                displayedFront = front
                displayed = state
                label.text = "$status · $expiry · $app · ${state.action}\n$client"
                pause.text = if (state.paused) "Resume" else "Pause"
                pause.contentDescription = "${pause.text} requests"
            }
            if (!shown) draw() else if (!reshape(draw)) {
                handler.postDelayed(this, RETRY_MS)
                return
            }
            if (!shown) host.attachControls {
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT,
                ).apply { gravity = Gravity.TOP }
                try {
                    unsettle()
                    wm!!.addView(window, params)
                    window.post {
                        if (window.isAttachedToWindow) {
                            // A layout still to come settles it instead.
                            if (!window.isLayoutRequested) updateBounds()
                            if (id < 0) identify()
                            if (id < 0) Sessions.pause()
                        }
                    }
                } catch (_: RuntimeException) { laidOut(null); Sessions.pause() }
            }
        }
        if (state != null) schedule(state)
    }

    fun hide() {
        if (window.parent != null) runCatching { wm?.removeViewImmediate(window) }
        displayed = null
        if (window.parent != null) return // Still there, so still reserved and identified.
        laidOut(null)
        extra.visibility = View.GONE
    }

    fun close() {
        handler.removeCallbacks(this)
        hide()
    }

    private companion object {
        const val RETRY_MS = 60L
    }
}
