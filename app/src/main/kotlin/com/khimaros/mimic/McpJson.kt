package com.khimaros.mimic

import android.util.JsonReader
import android.util.JsonToken
import java.io.StringReader
import org.json.JSONArray
import org.json.JSONObject

// Android's JSONObject(String) accepts comments, unquoted keys and trailing data.
// Read one value, preserving integer ids without a round trip through Double.
internal fun mcpJson(body: String): Any? = try {
    JsonReader(StringReader("[$body]")).use { reader ->
        reader.beginArray() // Android requires a container even for a scalar.
        val value = reader.value(0)
        reader.endArray()
        require(reader.peek() == JsonToken.END_DOCUMENT)
        value
    }
} catch (_: Exception) {
    null
}

private fun JsonReader.value(depth: Int): Any {
    require(depth <= 64)
    return when (peek()) {
        JsonToken.BEGIN_OBJECT -> {
            beginObject()
            val obj = JSONObject()
            while (hasNext()) {
                val key = nextName()
                require(!obj.has(key))
                obj.put(key, value(depth + 1))
            }
            endObject()
            obj
        }
        JsonToken.BEGIN_ARRAY -> {
            beginArray()
            val array = JSONArray()
            while (hasNext()) array.put(value(depth + 1))
            endArray()
            array
        }
        JsonToken.STRING -> nextString()
        JsonToken.NUMBER -> {
            val raw = nextString()
            raw.toLongOrNull() ?: raw.toDouble().also { require(it.isFinite()) }
        }
        JsonToken.BOOLEAN -> nextBoolean()
        JsonToken.NULL -> { nextNull(); JSONObject.NULL }
        else -> error("expected JSON value")
    }
}
