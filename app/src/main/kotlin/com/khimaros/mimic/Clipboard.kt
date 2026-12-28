package com.khimaros.mimic

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.widget.Toast
import java.security.MessageDigest
import java.util.UUID

// what the ui copies. a token or pairing code is marked as sensitive, so that android 13 and
// later does not show it in the clipboard preview, and is taken off the clipboard after a while if
// it is known to be there still.
// main thread only.
object Clipboard {
    // tells one copy from another. any app that reads the clipboard can see it, and put it on
    // something else, so it proves nothing by itself (see Secret).
    private const val EXTRA_COPY = "${BuildConfig.APPLICATION_ID}.copy"

    // ClipDescription.EXTRA_IS_SENSITIVE, which has a name only since android 13. older versions
    // do not know it, but a keyboard or clipboard app may.
    private const val EXTRA_SENSITIVE = "android.content.extra.IS_SENSITIVE"

    private val main = Handler(Looper.getMainLooper())

    // what was copied, to know it again: the id of the copy, and the sha-256 of the text. only in
    // memory, and the text itself is not kept.
    private class Secret(val copy: String, private val known: ByteArray) {
        // that very copy, with that very text and nothing else.
        fun isIn(clip: ClipData): Boolean {
            if (clip.itemCount != 1 || clip.description?.extras?.getString(EXTRA_COPY) != copy) return false
            val text = clip.getItemAt(0).text ?: return false
            return MessageDigest.isEqual(digest(text.toString()), known)
        }
    }

    // clears the last secret. it lasts as long as the process, not only the activity.
    private var clearing: Runnable? = null

    // the secret that was to be cleared when nobody could tell whether it was still there.
    private var overdue: Secret? = null

    fun copy(ctx: Context, value: String) = put(ctx, ClipData.newPlainText(ctx.getString(R.string.app_name), value))

    fun copySecret(ctx: Context, value: String, keepMs: Long) {
        val app = ctx.applicationContext
        val secret = Secret(UUID.randomUUID().toString(), digest(value))
        val clip = ClipData.newPlainText(app.getString(R.string.app_name), value)
        clip.description.extras = PersistableBundle().apply {
            putBoolean(EXTRA_SENSITIVE, true)
            putString(EXTRA_COPY, secret.copy)
        }
        put(app, clip)
        clearing = Runnable { clear(app, secret) }.also { main.postDelayed(it, keepMs) }
    }

    private fun put(ctx: Context, clip: ClipData) {
        // what this replaces needs no clearing any more, and the new content must not be cleared
        // for it.
        clearing?.let { main.removeCallbacks(it) }
        clearing = null
        overdue = null
        ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        Toast.makeText(ctx, R.string.copied, Toast.LENGTH_SHORT).show()
    }

    // the app is in front, and android tells it again what is on the clipboard.
    fun inFront(ctx: Context) {
        overdue?.let { clear(ctx.applicationContext, it) }
    }

    // only what is known to be this secret is cleared, and never what somebody else has copied
    // since, also if that has the id of this copy. the content is read only if it has: what others
    // have copied is none of our business, and android tells the user of such a look. android 10 and
    // later says what is on the clipboard only to the app in front, so otherwise the secret stays
    // there until the user comes back (see inFront), or for good if they do not.
    //
    // this is best effort. android has no way to clear the clipboard only if it still has a certain
    // content, so another app may copy something between the look and the clearing, and that is lost.
    private fun clear(app: Context, secret: Secret) {
        clearing = null
        overdue = null
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        val about = clipboard.primaryClipDescription
        if (about != null && about.extras?.getString(EXTRA_COPY) != secret.copy) return
        val now = if (about == null) null else clipboard.primaryClip
        if (now == null) {
            overdue = secret
            return
        }
        if (!secret.isIn(now)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) clipboard.clearPrimaryClip()
        else clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
    }

    private fun digest(text: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
}
