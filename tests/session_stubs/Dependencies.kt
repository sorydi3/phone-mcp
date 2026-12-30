@file:Suppress("UNUSED_PARAMETER")

package com.khimaros.mimic

import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo

// Compile Sessions.kt on hosts without an Android SDK. No simulated authorization.
object Access {
    class Revoked : java.io.IOException()
    fun held(): Boolean = error("compile only")
    fun <T> exclusive(work: () -> T): T = error("compile only")
}

object NodeTree {
    class Control
    fun control(node: AccessibilityNodeInfo, target: AccessibilityNodeInfo): Control = error("compile only")
}

object Blocklist {
    class Refused(message: String) : RuntimeException(message)
    const val CHANGED_ERROR = "changed"
    const val PAUSED_ERROR = "paused"
}

class MimicService {
    companion object { val instance: MimicService? = null }
    fun refreshControls() = Unit
    fun tellNotSaved() = Unit
}

object KeepAwake {
    fun clear(reason: String) = Unit
    fun interactive(): Boolean = error("compile only")
}

object Permissions {
    fun beginStop(ctx: Context, id: String): () -> Unit = error("compile only")
}

object Storage { class NotSaved : java.io.IOException() }
object WallClock { fun behind(now: Long): Boolean = error("compile only") }
