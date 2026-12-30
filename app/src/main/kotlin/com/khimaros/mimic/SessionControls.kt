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
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

// Separate from the non-interactive keep-awake indicator. Never move a
// touchable window under an injected finger. The service reserves its strip.
internal class SessionControls(private val host: MimicService) : Runnable {
    private val handler = Handler(Looper.getMainLooper())
    private val wm = host.getSystemService(WindowManager::class.java)
    private var displayed: Sessions.Badge? = null
    private val label = TextView(host).apply {
        textSize = 15f
        setTextColor(Color.WHITE)
        setSingleLine()
    }
    private val actions = LinearLayout(host)
    private val window = object : ScrollView(host) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maxHeight = resources.displayMetrics.heightPixels / 5
            super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST))
        }
    }.apply {
        setBackgroundColor(0xff142435.toInt())
        addView(LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            addView(HorizontalScrollView(host).apply { addView(label) })
            addView(HorizontalScrollView(host).apply { addView(actions) })
        })
    }
    @Volatile var id = -1
        private set

    @Volatile private var bounds: Rect? = null
    @Volatile private var attaching: java.util.concurrent.CountDownLatch? = null

    fun covers(x: Int, y: Int): Boolean {
        // Gesture checks run off the UI thread. Wait for actual screen coordinates.
        if (attaching?.await(500, java.util.concurrent.TimeUnit.MILLISECONDS) == false)
            throw Blocklist.Refused(Blocklist.UNKNOWN_ERROR)
        return bounds?.contains(x, y) == true
    }

    private fun laidOut(rect: Rect?) {
        bounds = rect
        attaching?.countDown()
        attaching = null
    }

    private fun updateBounds() {
        if (!window.isAttachedToWindow || window.width == 0 || window.height == 0) return
        val location = IntArray(2)
        window.getLocationOnScreen(location)
        laidOut(Rect(location[0], location[1], location[0] + window.width, location[1] + window.height))
    }

    private fun button(title: String, description: String, action: () -> Unit): Button =
        Button(host).apply {
            text = title
            contentDescription = description
            isAllCaps = false
            minimumHeight = (48 * resources.displayMetrics.density + 0.5f).toInt()
            minimumWidth = minimumHeight
            stateListAnimator = null
            setTextColor(Color.WHITE)
            setBackgroundColor(0xff243c55.toInt())
            filterTouchesWhenObscured = true
            setOnClickListener { action() }
            actions.addView(this)
        }

    private val pause = button("Pause", "Pause requests") {
        if (displayed?.paused == true) host.resumeSession() else Sessions.pause()
        refresh()
    }

    init {
        window.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateBounds() }
        button("Stop · clear allows", "Stop this client, remove allows and keep denials") {
            displayed?.let { Sessions.stop(host, it.client) }
            refresh()
        }
        actions.addView(View(host), (20 * host.resources.displayMetrics.density).toInt(), 1)
        button("Kill", "Kill all access until enabled in Phone MCP") {
            AppState.setAllSurfaces(host, false)
            refresh()
        }.setBackgroundColor(0xff982433.toInt())
        button("Back", "Back and pause. Unsaved changes may be lost") {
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
        if (state == null || !unlocked || host.promptUp()) {
            hide()
        } else {
            if (displayed == state && window.parent != null) {
                schedule(state)
                return
            }
            displayed = state
            val status = if (state.paused) "Paused" else "Active"
            val expiry = state.seconds?.let { "${(it + 59) / 60} min left" } ?: "ask each time"
            val client = if (state.name.isBlank() || state.name == state.client) state.client else "${state.name} (${state.client})"
            label.text = "$status · $expiry · $client · ${host.appName(state.app)} · ${state.cls}"
            pause.text = if (state.paused) "Resume" else "Pause"
            pause.contentDescription = "${pause.text} requests"
            if (window.parent == null) host.attachControls {
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT,
                ).apply { gravity = Gravity.TOP }
                try {
                    attaching = java.util.concurrent.CountDownLatch(1)
                    wm!!.addView(window, params)
                    window.post {
                        if (window.isAttachedToWindow) {
                            updateBounds()
                            id = runCatching { window.createAccessibilityNodeInfo().windowId }.getOrDefault(-1)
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
        if (window.parent == null) laidOut(null)
        id = -1
        displayed = null
    }

    fun close() {
        handler.removeCallbacks(this)
        hide()
    }
}
