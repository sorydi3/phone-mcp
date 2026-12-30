package com.khimaros.mimic

import java.util.Date

// Muse's critique: say what is delegated and what cannot be undone.
// A point or selector cannot prove that the control behind it is harmless.
object SessionPolicy {
    const val TTL = 600_000L
    private val consequence = Regex(
        """(?i)\b(send|delete|pay|share|purchase|transfer|power|lock|enviar|borrar|eliminar|pagar|comprar|compartir|transferir|esborrar|suprimir|trametre|envia|esborra|elimina|paga|compra|comparteix|transfereix)\b"""
    )
    private val key = Regex("""(?:\b|(?<=_)|(?<=[a-z0-9])(?=[A-Z]))(?i:(?:api|auth|access|refresh)[ _-]*(?:key|token)|pass(?:word|code)?|secret|token|key|auth(?:orization)?|otp|pin|credential|bearer)\b""")
    private val queryKey = Regex("""(?i)^(?:apikey|accesstoken|refreshtoken|signature|sig|pwd|code)$""")
    private val secret = Regex(
        """($key(?:\s*[:=]\s*|\s+(?:is\s+)?)(?:[Bb]earer\s+)?)("[^"]*"|'[^']*'|[^\s&,;]+)|\d{4,}|[A-Za-z0-9_=-]{24,}"""
    )
    private fun hidden(value: String) = "[hidden • ${value.length} characters]"
    private fun mask(value: String) = secret.replace(value) {
        it.groupValues[1] + hidden(it.groups[2]?.value ?: it.value)
    }

    private fun sensitiveName(name: String): Boolean {
        val words = name.replace(Regex("(?<=[a-z0-9])(?=[A-Z])"), " ").replace('_', ' ')
        return key.containsMatchIn(words) || queryKey.matches(words)
    }

    private fun decode(value: String) = runCatching { java.net.URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)

    private fun maskUri(uri: String, depth: Int = 0): String {
        if (depth >= 5) return hidden(uri)
        val base = uri.substringBefore('#')
        val path = base.substringBefore('?').replace(Regex("""^((?:[^:/?#]+:)?//)([^/]*@)""")) {
            it.groupValues[1] + hidden(it.groupValues[2].dropLast(1)) + "@"
        }
        val query = if ('?' !in base) "" else "?" + Regex("""([^&;=]+)=([^&;]*)""").replace(base.substringAfter('?')) {
            val (name, value) = it.destructured
            val decoded = decode(value)
            name + "=" + when {
                sensitiveName(decode(name)) -> hidden(value)
                '?' in decoded || "://" in decoded || '%' in decoded -> {
                    val nested = maskUri(decoded, depth + 1)
                    if (nested == decoded && '%' !in decoded) value else hidden(value)
                }
                else -> value
            }
        }
        return path + query + if ('#' in uri) "#" + mask(maskUri(uri.substringAfter('#'), depth + 1)) else ""
    }

    fun maskIntent(description: String) = description.lines().joinToString("\n") {
        if (it.startsWith("uri: ")) "uri: " + maskUri(it.substring(5)) else it
    }

    private val arguments = listOf(Extras.TEXT, Extras.QUERY, Extras.BY, Extras.MATCH, Extras.PACKAGE,
        Extras.URI, Extras.COMPONENT, Extras.ACTION, Extras.DIRECTION, Extras.NAV, Extras.FIELDS,
        Extras.FILTER, Extras.FORMAT, Extras.MAX_DEPTH, Extras.TIMEOUT, Extras.WAIT, Extras.STEPS,
        Extras.SKIP_VISIBLE, Extras.X, Extras.Y, Extras.X2, Extras.Y2, Extras.DURATION, Extras.FUZZY,
        Extras.QUALITY, Extras.SCALE)
    internal fun <T> underlying(apps: List<T>, focused: (T) -> Boolean): T? =
        apps.singleOrNull(focused) ?: apps.singleOrNull()

    fun oversized(get: (String) -> String?) = arguments.any { (get(it)?.length ?: 0) > 2000 }

    // A scroll with a query answers with the nodes it found, like find does.
    fun readsScreen(action: String, get: (String) -> String?) =
        ActionClass.of(action) == ActionClass.READ || action == Cmd.SCROLL && !get(Extras.QUERY).isNullOrEmpty()

    // What leaves the phone if this is approved.
    fun shares(cls: String, readsScreen: Boolean) = when {
        cls == ActionClass.SCREENSHOT -> "Shares one screenshot of the whole screen."
        cls == ActionClass.READ -> "Shares screen text. Screenshots off."
        cls == ActionClass.PACKAGES -> "Shares your app list. Screenshots off."
        readsScreen -> "Shares matching screen text and the action result. Screenshots off."
        else -> "Shares the action result. Screenshots off."
    }

    fun actionName(action: String) = when (action) {
        Cmd.DUMP -> "read screen"
        Cmd.FIND -> "find on screen"
        Cmd.WAIT -> "wait for text"
        Cmd.GLOBAL -> "navigate"
        Cmd.PACKAGES -> "list apps"
        else -> action.lowercase().replace('_', ' ')
    }

    // Where a scroll's drag goes: x1, y1, x2, y2, or null for an unknown direction. Android
    // gives a drag to the window it starts in, so it has to start below the session controls,
    // which reserve the screen down to `reserved`. If they leave too little room, the path
    // stays as it is, and the gesture check refuses it.
    fun scrollPath(direction: String, w: Int, h: Int, reserved: Int): List<Int>? {
        val cx = w / 2
        val cy = h / 2
        val dx = (w * Defaults.SCROLL_FRACTION / 2).toInt()
        val dy = (h * Defaults.SCROLL_FRACTION / 2).toInt()
        val low = cy + dy
        val clear = if (reserved > 0) reserved + h / 50 else 0
        val high = maxOf(cy - dy, clear).takeIf { low - it >= h / 10 } ?: (cy - dy)
        val row = maxOf(cy, clear).takeIf { it <= low } ?: cy
        return when (direction) {
            "down" -> listOf(cx, low, cx, cy - dy)
            "up" -> listOf(cx, high, cx, low)
            "right" -> listOf(cx + dx, row, cx - dx, row)
            "left" -> listOf(cx - dx, row, cx + dx, row)
            else -> null
        }
    }

    data class Preview(
        val text: String, val eligible: Boolean, val unavailable: Boolean = false, val readsScreen: Boolean = false,
    ) {
        fun missingTarget() = Preview("Target not found or unavailable. No action will run.\n$text", false, true)
    }

    fun preview(action: String, app: String, get: (String) -> String?) = preview(action, app, null, get)

    fun preview(action: String, app: String, label: String?, get: (String) -> String?, details: List<String> = emptyList()): Preview {
        val read = ActionClass.of(action) == ActionClass.READ
        val shared = readsScreen(action, get)
        val selector = read || action == Cmd.SCROLL || action == Cmd.SET_TEXT ||
            action == Cmd.CLICK && (get(Extras.BY) ?: "coords") != "coords"
        val query = get(Extras.QUERY)?.takeIf { selector || action == Cmd.PACKAGES }
        val value = get(Extras.TEXT)?.takeIf { action == Cmd.SET_TEXT }
        val nav = get(Extras.NAV)?.takeIf { action == Cmd.GLOBAL }
        val direction = get(Extras.DIRECTION)?.takeIf { action == Cmd.SCROLL }
        val by = get(Extras.BY)?.ifBlank { null } ?: "text"
        val match = get(Extras.MATCH) ?: Defaults.MATCH
        val inputs = mutableListOf(app)
        if (action == Cmd.LAUNCH) {
            inputs.addAll(listOfNotNull(get(Extras.URI)?.let { maskUri(it) }, get(Extras.COMPONENT), get(Extras.ACTION)))
        }
        fun display(s: String, sensitive: Boolean = false): String {
            inputs.add(s)
            val shown = if (sensitive) hidden(s) else mask(s)
            return "“" + shown.replace(Regex("[\\p{C}\\p{Zl}\\p{Zp}]")) { "\\u%04x".format(it.value[0].code) } + "”"
        }
        val names = listOfNotNull(label) + details
        val target = (query?.takeIf { it.isNotEmpty() }?.let {
            if (selector) "${display(it)} (by ${display(by)}, match ${display(match)})" else display(it)
        } ?: "the focused field") + names.mapIndexed { index, name ->
            val kind = if (index == 0) "control" else "matched detail"
            val shown = display(name)
            val summary = if (action == Cmd.SET_TEXT && name.length > 160) {
                val excerpt = if (shown.length > 162) "${shown.take(161)}…”" else shown
                "$excerpt (${name.length} characters)"
            } else shown
            " · $kind $summary"
        }.joinToString("")
        val sensitive = (names + listOfNotNull(query)).any {
            val field = it.substringAfterLast('/').trim().removeSuffix(":")
            sensitiveName(field) && '=' !in field && ':' !in field
        }
        fun coordinate(field: String) = get(field)?.trim()?.toIntOrNull()
        val point = "(${coordinate(Extras.X)}, ${coordinate(Extras.Y)})"
        val navigation = direction in setOf("up", "down") || action == Cmd.GLOBAL && nav == "back"
        val what = when (action) {
            Cmd.DUMP -> "Copy the screen structure and visible text" + (query?.let { " matching $target" } ?: "")
            Cmd.FIND, Cmd.WAIT -> "Read the screen for $target"
            Cmd.SET_TEXT -> "Replace $target with ${value?.let { display(it, sensitive) } ?: "[missing]"}"
            Cmd.SCREENSHOT -> "Copy an image of the entire screen"
            Cmd.LAUNCH -> "Open the app or link"
            Cmd.PACKAGES -> "List installed launchable apps" + (query?.let { " matching $target" } ?: "")
            Cmd.GLOBAL -> "Use system navigation ${nav?.let { display(it) }}"
            Cmd.SCROLL -> "Scroll ${direction?.let { display(it) } ?: "[missing direction]"}" +
                (if (shared) " looking for $target" else "") +
                (get(Extras.STEPS)?.toIntOrNull()?.let { " (up to $it steps)" } ?: "") +
                (if (shared) " and copy the matching screen text" else "")
            Cmd.CLICK -> "Activate " + if (get(Extras.BY) == null || get(Extras.BY) == "coords") point else target
            Cmd.TAP -> "Tap $point"
            Cmd.LONG_PRESS -> "Press and hold $point"
            Cmd.SWIPE -> "Swipe from $point to (${coordinate(Extras.X2)}, ${coordinate(Extras.Y2)})"
            else -> "Unknown action"
        }
        val risk = inputs.firstNotNullOfOrNull { consequence.find(it)?.value }
        val reason = when {
            risk != null && action != Cmd.LAUNCH && risk !in what && risk !in app ->
                "Possible sensitive action. It may be irreversible."
            risk != null -> "Possible $risk action. It may be irreversible."
            action == Cmd.SCREENSHOT -> "Private content may be captured. Copies cannot be recalled."
            read || action == Cmd.PACKAGES -> "The assistant can keep a copy. Access cannot be undone."
            action == Cmd.SET_TEXT -> "Existing text may be lost. Undo is not guaranteed."
            action == Cmd.SCROLL && shared -> "The view may change. The assistant can keep a copy of what it finds."
            navigation -> "The view may change or close. Back may not restore it."
            else -> "The resulting change is unknown and may be irreversible."
        }
        val where = if (app == "*") "on this phone" else "in $app"
        val filter = get(Extras.PACKAGE)?.takeIf { read || action == Cmd.SCROLL }
        val eligible = risk == null && (read || navigation) && value == null &&
            (filter.isNullOrBlank() || filter == app) && app !in setOf("*", "(screen)", "")
        return Preview("$what $where.\n$reason", eligible, readsScreen = shared)
    }
}

data class SessionGrant(val client: String, val app: String, val wall: Long, val elapsed: Long) {
    // Length-prefixed identity, both deadlines. Match the exact live grant.
    fun snapshot() = "1|${client.length}|$client|${app.length}|$app|${wall + SessionPolicy.TTL}|${elapsed + SessionPolicy.TTL}"

    fun remaining(now: Long, tick: Long): Long {
        if (wall <= 0 || elapsed < 0 || now < wall || tick < elapsed ||
            maxOf(wall, elapsed) > Long.MAX_VALUE - SessionPolicy.TTL) return 0
        return (SessionPolicy.TTL - maxOf(now - wall, tick - elapsed)).coerceAtLeast(0)
    }

    fun covers(id: String, target: String, eligible: Boolean, now: Long, tick: Long) =
        eligible && client == id && target == app && remaining(now, tick) > 0
}

class SessionState {
    var grant: SessionGrant? = null
    var paused = false
        private set
    var epoch = Any()
        private set

    fun pause() { paused = true; epoch = Any() }
    fun resume(front: String, now: Long, tick: Long) {
        grant = grant?.takeIf { it.covers(it.client, front, true, now, tick) }
        paused = false
        epoch = Any()
    }
    fun invalidate() { grant = null; epoch = Any() }
    fun stop() { invalidate(); paused = false }
    fun kill() = stop() // AppState owns the persistent surface switches.
}

class Receipt(val client: String, val start: Long, val name: String = client) {
    var end: Long? = null
    var previousApp: String? = null
    var app = ""
    var lastAction = ""
        private set
    private val apps = linkedSetOf<String>()
    private val counts = linkedMapOf<String, Int>()
    var approvals = 0
    var denials = 0
    var failures = 0
    private var screenshots = 0
    private var dumps = 0

    fun record(target: String, kind: String, action: String, readsScreen: Boolean) {
        app = target
        lastAction = action
        apps.add(target)
        counts[kind] = (counts[kind] ?: 0) + 1
        if (readsScreen) dumps++
        if (action == Cmd.SCREENSHOT) screenshots++
    }

    private fun identity() = if (name.isBlank() || name == client) client else "$name ($client)"

    fun summary() = "Assistant ${identity()} · ${apps.joinToString()}\nStarted ${Date(start)}\n" +
        (end?.let { "Ended ${Date(it)}" } ?: "In progress") +
        "\nApps ${apps.size} · Actions requested ${counts.values.sum()}\n" + counts.map { "${it.key} ${it.value}" }.joinToString() +
        "\nScreenshots $screenshots · screen text requests $dumps\nApprovals $approvals · denials $denials · failures $failures"
}
