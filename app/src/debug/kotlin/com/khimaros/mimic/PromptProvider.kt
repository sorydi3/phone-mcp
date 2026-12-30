package com.khimaros.mimic

import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

// A pending ordered command broadcast may be waiting for this very prompt.
// Query over Binder so inspection never queues behind that broadcast.
class PromptProvider : ContentProvider() {
    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor {
        val bytes = promptViews().toString().toByteArray(Charsets.UTF_8)
        return MatrixCursor(arrayOf("snapshot")).apply {
            addRow(arrayOf<Any>(Base64.encodeToString(bytes, Base64.NO_WRAP)))
        }
    }

    // Read only. The test still taps the real overlay through adb input.
    private fun promptViews(): JSONObject {
        val task = FutureTask(Callable {
            val nodes = JSONArray()
            val service = MimicService.instance
            val root = service?.let {
                MimicService::class.java.getDeclaredField("overlayView").apply { isAccessible = true }
                    .get(it) as? android.view.View
            }
            if (root != null) {
                for (id in listOf(R.id.prompt_title, R.id.prompt_text, R.id.prompt_intent,
                        R.id.prompt_allow, R.id.prompt_session, R.id.prompt_deny)) {
                    val view = root.findViewById<android.widget.TextView>(id)
                    if (!view.isShown || !view.isLaidOut) continue
                    val xy = IntArray(2)
                    view.getLocationOnScreen(xy)
                    nodes.put(JSONObject().put("resource-id", view.resources.getResourceName(id))
                        .put("text", view.text.toString()).put("class", view.javaClass.name)
                        .put("bounds", "[${xy[0]},${xy[1]}][${xy[0]+view.width},${xy[1]+view.height}]"))
                }
            }
            JSONObject().put("nodes", nodes)
        })
        Handler(Looper.getMainLooper()).post(task)
        return task.get(3, TimeUnit.SECONDS)
    }
}
