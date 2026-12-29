package com.khimaros.mimic

import android.content.Context
import android.os.SystemClock
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject

// a minimal in-app mcp server over streamable http (json-rpc 2.0). it exposes the
// view/interact commands as mcp tools backed by the same Commands core. each POST
// is handled statelessly and answered with application/json; notifications get a
// 202 with no body. enough for request/response tool use by an mcp client.
object Mcp {

    // Auth, rate and concurrency limits, and the surface permit precede this boundary.
    fun handle(ctx: Context, verb: String, headers: Map<String, String>, body: String,
               record: TokenStore.Record, permit: Access.Permit): Pair<String, String> {
        fun reject(status: String, reason: String) = status to JSONObject().put("error", reason).toString()
        if ("origin" in headers) return reject("403 Forbidden", "browser origins disabled")
        val version = headers["mcp-protocol-version"]
        if (version != null && version != Host.MCP_PROTOCOL)
            return reject("400 Bad Request", "unsupported protocol version")
        if (verb != "POST") return reject("405 Method Not Allowed", "POST only")
        if (!headers["content-type"]?.substringBefore(';').orEmpty().trim().equals("application/json", true))
            return reject("415 Unsupported Media Type", "expected application/json")
        if (!acceptsJson(headers["accept"]))
            return reject("406 Not Acceptable", "application/json required")

        val req = mcpJson(body) ?: return "400 Bad Request" to rpcError(null, -32700, "parse error")
        fun invalid() = "400 Bad Request" to rpcError(null, -32600, "invalid request")
        if (req !is JSONObject || req.opt("jsonrpc") != "2.0" || req.has("result") || req.has("error"))
            return invalid()
        val method = req.opt("method") as? String ?: return invalid()
        val params = req.optJSONObject("params")
        val malformed = (req.has("params") && params == null) ||
            (params?.has("_meta") == true && params.optJSONObject("_meta") == null)
        // No notification, including a misaddressed tools/call, may dispatch.
        if (!req.has("id")) return if (malformed) "400 Bad Request" to "" else "202 Accepted" to ""
        val id = req.opt("id")
        if (id !is String && id !is Long && id !is Int) return invalid()
        fun badParams() = "200 OK" to rpcError(id, -32602, "invalid params")
        if (malformed && method != "tools/call") return badParams()
        val result = when (method) {
            "initialize" -> {
                val info = params?.optJSONObject("clientInfo")
                if (params == null || (params.opt("protocolVersion") as? String).isNullOrBlank() ||
                    params.optJSONObject("capabilities") == null || info?.opt("name") !is String ||
                    info?.opt("version") !is String) return badParams()
                initializeResult()
            }
            "ping" -> JSONObject()
            "tools/list" -> {
                if (params?.has("cursor") == true) return badParams() // no cursors issued
                JSONObject().put("tools", TOOLS)
            }
            "tools/call" -> {
                val name = params?.opt("name") as? String
                val action = name?.let { TOOL_ACTION[it] } ?: NO_ACTION
                val args = params?.optJSONObject("arguments") ?: JSONObject()
                if (malformed || name == null || action == NO_ACTION ||
                    (params?.has("arguments") == true && params.optJSONObject("arguments") == null) ||
                    !validArguments(name, args)) {
                    Commands.invalidCall(ctx, record, permit, action)
                    if (!malformed && name != null && action == NO_ACTION)
                        return "200 OK" to rpcError(id, -32602, "unknown tool")
                    return badParams()
                }
                try {
                    measured(Stage.MCP_COMMAND) { callTool(ctx, action, args, record, permit) }
                } catch (_: RuntimeException) {
                    // Revocation (IOException) and interruption still abort delivery.
                    return "200 OK" to rpcError(id, -32603, "internal error")
                }
            }
            else -> return "200 OK" to rpcError(id, -32601, "method not found")
        }
        return "200 OK" to rpcResult(id, result)
    }

    private fun acceptsJson(header: String?): Boolean {
        if (header == null) return true
        val ranges = header.lowercase().split(',').map { item -> item.split(';').map { it.trim() } }
        for (type in listOf("application/json", "application/*", "*/*")) {
            val matches = ranges.filter { it.first() == type }
            if (matches.isNotEmpty()) return matches.any { parts ->
                val q = parts.drop(1).firstOrNull { it.substringBefore('=').trim() == "q" }
                q == null || (q.substringAfter('=').trim().toDoubleOrNull() ?: 0.0).let { it > 0 && it <= 1 }
            }
        }
        return false
    }

    private fun validArguments(name: String, args: JSONObject): Boolean {
        val schema = SCHEMAS.getValue(name)
        val required = schema.optJSONArray("required")
        if (required != null && (0 until required.length()).any { !args.has(required.getString(it)) }) return false
        val props = schema.getJSONObject("properties")
        return args.keys().asSequence().all { key ->
            val spec = props.optJSONObject(key) ?: return@all false
            val v = args.get(key)
            val choices = spec.optJSONArray("enum")
            when (spec.getString("type")) {
                "integer" -> v is Long || v is Int
                "number" -> v is Number
                "boolean" -> v is Boolean
                "string" -> v is String && (choices == null || (0 until choices.length()).any { choices.get(it) == v })
                else -> false
            }
        }
    }

    private fun initializeResult(): JSONObject {
        return JSONObject()
            .put("protocolVersion", Host.MCP_PROTOCOL)
            .put("capabilities", JSONObject().put("tools", JSONObject()))
            .put("serverInfo", JSONObject().put("name", Host.SERVER_NAME).put("version", Host.VERSION))
    }

    private fun callTool(ctx: Context, action: String, args: JSONObject,
                         record: TokenStore.Record, permit: Access.Permit): JSONObject {
        val get = { k: String -> if (args.has(k) && !args.isNull(k)) args.get(k).toString() else null }
        val promptBy = SystemClock.uptimeMillis() + Defaults.PROMPT_TIMEOUT_HTTP_MS
        val result = Commands.runGuarded(ctx, action, get, record, promptBy, permit)
        val data = result.data
        if (result.ok && data is ByteArray) {
            return imageResult(data, get(Extras.FORMAT))
        }
        // action results carry a terse json flag ({"launched":true}); a model can
        // misread that as failure, so map success to a plain affirmative. isError
        // already distinguishes failure (where the text is the error message).
        val text = when {
            !result.ok -> result.error ?: "error"
            data is String -> data
            data is JSONObject && data.optBoolean("launched") -> "launched the app"
            data is JSONObject && data.optBoolean("performed") -> "performed"
            data != null -> measured(Stage.MCP_DATA) { data.toString() }
            else -> "ok"
        }
        return toolResult(text, isError = !result.ok)
    }

    private fun toolResult(text: String, isError: Boolean): JSONObject = JSONObject()
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
        .put("isError", isError)

    private fun imageResult(bytes: ByteArray, format: String?): JSONObject {
        val mime = if (format == "jpeg" || format == "jpg") "image/jpeg" else "image/png"
        val block = JSONObject()
            .put("type", "image")
            .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
            .put("mimeType", mime)
        return JSONObject().put("content", JSONArray().put(block)).put("isError", false)
    }

    private fun rpcResult(id: Any?, result: Any): String = measured(Stage.MCP_RPC) {
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id ?: JSONObject.NULL)
            .put("result", result)
            .toString()
    }

    private fun rpcError(id: Any?, code: Int, message: String): String = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id ?: JSONObject.NULL)
        .put("error", JSONObject().put("code", code).put("message", message))
        .toString()

    // ---- tool catalog ----

    private const val NO_ACTION = ""  // not one of Cmd

    private val TOOL_ACTION = mapOf(
        "mimic_status" to Cmd.STATUS,
        "mimic_dump" to Cmd.DUMP,
        "mimic_find" to Cmd.FIND,
        "mimic_tap" to Cmd.TAP,
        "mimic_long_press" to Cmd.LONG_PRESS,
        "mimic_swipe" to Cmd.SWIPE,
        "mimic_click" to Cmd.CLICK,
        "mimic_set_text" to Cmd.SET_TEXT,
        "mimic_global" to Cmd.GLOBAL,
        "mimic_scroll" to Cmd.SCROLL,
        "mimic_wait" to Cmd.WAIT,
        "mimic_packages" to Cmd.PACKAGES,
        "mimic_launch" to Cmd.LAUNCH,
        "mimic_screenshot" to Cmd.SCREENSHOT,
    )

    private fun prop(type: String, desc: String, enum: List<String>? = null): JSONObject {
        val o = JSONObject().put("type", type).put("description", desc)
        enum?.let { o.put("enum", JSONArray(it)) }
        return o
    }

    private fun schema(required: List<String>, props: Map<String, JSONObject>): JSONObject {
        val p = JSONObject()
        props.forEach { (k, v) -> p.put(k, v) }
        return JSONObject().put("type", "object").put("additionalProperties", false).put("properties", p).also {
            if (required.isNotEmpty()) it.put("required", JSONArray(required))
        }
    }

    private fun tool(name: String, description: String, schema: JSONObject): JSONObject =
        JSONObject().put("name", name).put("description", description).put("inputSchema", schema)

    private val FILTER = prop("string", "interactive | text | visible | all; comma-combine to require several at once, e.g. 'interactive,visible' for the rows you can actually reach")
    private val FORMAT = prop("string", "tree | flat | compact", listOf("tree", "flat", "compact"))
    private val BY = prop("string", "text | id | class | desc", listOf("text", "id", "class", "desc"))
    private val MATCH = prop("string", "exact | contains | regex", listOf("exact", "contains", "regex"))
    private val DEPTH = prop("integer", "max tree depth (-1 = unlimited)")
    private val PACKAGE = prop("string", "restrict to one app package")
    private val FIELDS = prop("string", "comma list: class,text,desc,label,id,bounds,center,actions. in compact format these become the columns, in the order given. Include label for interactive rows named by child text.")

    private val TOOLS: JSONArray = JSONArray(listOf(
        tool("mimic_status", "report whether the service is enabled and which surfaces are on", schema(emptyList(), emptyMap())),
        tool("mimic_dump", "dump the active window node tree; filter on-device to keep output small. For smaller results use format=compact, fields=center,text,desc. Include label for interactive rows named by child text.",
            schema(emptyList(), mapOf("filter" to FILTER, "format" to FORMAT, "max_depth" to DEPTH, "package" to PACKAGE, "fields" to FIELDS))),
        tool("mimic_find", "find nodes matching a query; returns a flat match list by default. For smaller results use format=compact, fields=center,text,desc. Include label for interactive rows named by child text.",
            schema(listOf("query"), mapOf(
                "query" to prop("string", "the text/id/class/desc to match"),
                "by" to BY, "match" to MATCH, "format" to FORMAT, "fields" to FIELDS, "filter" to FILTER, "max_depth" to DEPTH, "package" to PACKAGE))),
        tool("mimic_tap", "tap at screen coordinates",
            schema(listOf("x", "y"), mapOf("x" to prop("integer", "x px"), "y" to prop("integer", "y px"), "duration" to prop("integer", "ms")))),
        tool("mimic_long_press", "long press at screen coordinates",
            schema(listOf("x", "y"), mapOf("x" to prop("integer", "x px"), "y" to prop("integer", "y px"), "duration" to prop("integer", "ms")))),
        tool("mimic_swipe", "swipe from (x,y) to (x2,y2)",
            schema(listOf("x", "y", "x2", "y2"), mapOf(
                "x" to prop("integer", "start x"), "y" to prop("integer", "start y"),
                "x2" to prop("integer", "end x"), "y2" to prop("integer", "end y"), "duration" to prop("integer", "ms")))),
        tool("mimic_click", "click a node found by text/id/class/desc, or tap coordinates (by=coords)",
            schema(emptyList(), mapOf(
                "by" to prop("string", "coords | text | id | class | desc", listOf("coords", "text", "id", "class", "desc")),
                "query" to prop("string", "value to match when by is not coords"),
                "x" to prop("integer", "x px when by=coords"), "y" to prop("integer", "y px when by=coords"), "match" to MATCH))),
        tool("mimic_set_text", "set the text of an editable node located by text/id/class/desc; with no by/query, type into the currently focused field",
            schema(listOf("text"), mapOf("text" to prop("string", "text to enter"), "by" to BY, "query" to prop("string", "value to match (omit to target the focused field)"), "match" to MATCH))),
        tool("mimic_global", "perform a global navigation action",
            schema(listOf("nav"), mapOf("nav" to prop("string", "back | home | recents | notifications", listOf("back", "home", "recents", "notifications"))))),
        tool("mimic_scroll", "scroll the active window in a direction; with a query, keep scrolling until a node matching it is visible on screen (returns the visible matches), stopping at the end of the content or the timeout. For smaller results use format=compact, fields=center,text,desc. Include label for interactive rows named by child text.",
            schema(listOf("direction"), mapOf(
                "direction" to prop("string", "the content-reveal direction: up | down | left | right", listOf("up", "down", "left", "right")),
                "query" to prop("string", "scroll until an on-screen node matches this text/id/class/desc; omit to scroll once"),
                "by" to BY, "match" to MATCH, "filter" to FILTER, "package" to PACKAGE,
                "format" to FORMAT, "fields" to FIELDS, "max_depth" to DEPTH,
                "steps" to prop("integer", "max scrolls with a query, or exact scrolls without one (default 1)"),
                "skip_visible" to prop("boolean", "ignore matches already on screen; keep scrolling to the next occurrence in this direction"),
                "timeout" to prop("number", "seconds to keep scrolling for a match (default 10)")))),
        tool("mimic_wait", "wait until a node matching the query appears in the active window (polls); returns the matches, or fails on timeout. For smaller results use format=compact, fields=center,text,desc. Include label for interactive rows named by child text.",
            schema(listOf("query"), mapOf(
                "query" to prop("string", "the text/id/class/desc to wait for"),
                "by" to BY, "match" to MATCH, "filter" to FILTER, "package" to PACKAGE,
                "format" to FORMAT, "fields" to FIELDS, "max_depth" to DEPTH,
                "timeout" to prop("number", "seconds to wait (default 10)")))),
        tool("mimic_packages", "list launchable apps as {package, label, component}; optionally filter by a substring of either. the component can be passed straight to mimic_launch",
            schema(emptyList(), mapOf(
                "query" to prop("string", "filter by package or label substring"),
                "fuzzy" to prop("boolean", "approximate (edit-distance) match, tolerating typos")))),
        tool("mimic_launch", "launch an app (by package, or a component from mimic_packages); with wait=true, block until the app is foreground. any other component, action, or uri is put to the user for approval every time",
            schema(emptyList(), mapOf(
                "package" to prop("string", "launch this app's main activity"),
                "component" to prop("string", "explicit 'pkg/.Activity'"),
                "action" to prop("string", "an intent action"),
                "uri" to prop("string", "data uri (with action, or opened via ACTION_VIEW)"),
                "wait" to prop("boolean", "block until the launched app owns the active window"),
                "timeout" to prop("number", "seconds to wait when wait=true (default 10)")))),
        tool("mimic_screenshot", "capture the screen as an image -- a last resort; prefer the text tree (dump/find) which is far cheaper",
            schema(emptyList(), mapOf(
                "format" to prop("string", "png | jpeg", listOf("png", "jpeg")),
                "quality" to prop("integer", "jpeg quality 1-100"),
                "scale" to prop("number", "downscale factor 0-1")))),
    ))

    private val SCHEMAS = (0 until TOOLS.length()).associate { index ->
        val tool = TOOLS.getJSONObject(index)
        tool.getString("name") to tool.getJSONObject("inputSchema")
    }
}
