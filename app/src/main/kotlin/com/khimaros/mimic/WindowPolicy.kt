package com.khimaros.mimic

import android.graphics.Rect
import android.view.accessibility.AccessibilityWindowInfo as Window

// IDs come from our attached views. Never trust a title, widget class or package
// to distinguish an assistant control from the user's activity or a dialog.
internal data class WindowPolicy(val badge: Int, val controls: Int, val prompt: Int) {
    enum class Kind { BADGE, CONTROLS, PROMPT, APP, IME, SYSTEM, UNKNOWN }

    fun kind(window: Window): Kind {
        val id = window.id
        if (id < 0) return Kind.UNKNOWN
        if (id == prompt) return Kind.PROMPT // even a stale or differently typed approval blocks input
        return when (window.type) {
            Window.TYPE_ACCESSIBILITY_OVERLAY -> when (id) {
                controls -> Kind.CONTROLS
                badge -> Kind.BADGE
                else -> Kind.UNKNOWN
            }
            Window.TYPE_APPLICATION -> Kind.APP
            Window.TYPE_INPUT_METHOD -> Kind.IME
            Window.TYPE_SYSTEM -> Kind.SYSTEM
            else -> Kind.UNKNOWN
        }
    }

    fun indicator(window: Window) = when (kind(window)) {
        Kind.BADGE, Kind.CONTROLS -> true
        else -> false
    }

    fun underlying(shown: List<Window>): Window? =
        SessionPolicy.underlying(shown.filter { it.type == Window.TYPE_APPLICATION }) { it.isFocused }

    enum class Input { OWN, UNKNOWN, AVOID, KNOWN }

    // Inspect every non-indicator window, including inactive split-screen and PiP roots.
    fun input(window: Window, owner: String?, own: String): Input = when {
        owner == own || kind(window) == Kind.PROMPT -> Input.OWN
        window.type == Window.TYPE_SPLIT_SCREEN_DIVIDER -> Input.AVOID
        window.type == Window.TYPE_SYSTEM && owner.isNullOrBlank() -> Input.AVOID
        window.type == Window.TYPE_ACCESSIBILITY_OVERLAY && !owner.isNullOrBlank() -> Input.AVOID
        owner.isNullOrBlank() || kind(window) == Kind.UNKNOWN -> Input.UNKNOWN
        else -> Input.KNOWN
    }

    // Only physical input has a path. Missing geometry cannot prove separation.
    fun permits(input: Input, bounds: Rect, path: Rect): Boolean = when (input) {
        Input.KNOWN -> true
        Input.AVOID -> !bounds.isEmpty && !Rect.intersects(bounds, path)
        else -> false
    }
}
