package com.khimaros.mimic

import android.graphics.Rect
import android.view.accessibility.AccessibilityWindowInfo as Window

object BuildConfig {
    const val APPLICATION_ID = "fixture"
    const val VERSION_NAME = "fixture"
}

private fun mapsWindowStack() {
    val own = "com.sorydi3.phonemcp"
    val policy = WindowPolicy(badge = 7, controls = 8, prompt = 9)
    val maps = Window(3, Window.TYPE_APPLICATION, "com.google.android.apps.maps", "android.widget.FrameLayout",
        "Maps", layer = 1, isFocused = true)
    val main = maps.copy(id = 4, owner = own, title = "Phone MCP", isFocused = false)
    val active = Window(8, Window.TYPE_ACCESSIBILITY_OVERLAY, own, "android.widget.ScrollView", null, 5)
    val paused = active.copy(title = "", layer = 6)
    val badge = active.copy(id = 7, className = "android.widget.TextView", owner = null)
    val prompt = active.copy(id = 9, type = Window.TYPE_SYSTEM, isFocused = true)
    fun resolve(vararg stack: Window): String? {
        val shown = stack.toList()
        if (shown.filterNot(policy::indicator).any {
                policy.input(it, it.owner, own) in setOf(WindowPolicy.Input.UNKNOWN, WindowPolicy.Input.OWN)
            }) return null
        return policy.underlying(shown)?.owner
    }
    for (controls in listOf(active, paused)) {
        check(policy.indicator(controls))
        check(resolve(controls, maps, badge) == maps.owner)
        check(resolve(maps, controls, main) == null)
        check(resolve(main, controls) == null)
    }
    check(policy.input(main, own, own) == WindowPolicy.Input.OWN)
    check(!policy.indicator(main.copy(id = 8)))
    val foreign = active.copy(id = 42, owner = "foreign.reader")
    check(resolve(maps, foreign.copy(owner = null)) == null)
    val system = foreign.copy(type = Window.TYPE_SYSTEM, owner = null)
    for ((window, bounds) in listOf(
        system to Rect(0, 0, 1080, 90), system to Rect(0, 2280, 1080, 2400),
        system to Rect(1020, 400, 1080, 800),
        system.copy(type = 5, owner = "android") to Rect(0, 1190, 1080, 1210),
        foreign to Rect(0, 600, 80, 900),
    )) {
        val input = policy.input(window, window.owner, own)
        check(resolve(maps, window, active, badge) == maps.owner)
        check(policy.permits(input, bounds, Rect(419, 197, 420, 198)))
        check(!policy.permits(input, bounds, Rect(bounds.left, bounds.top, bounds.left + 1, bounds.top + 1)))
        check(!policy.permits(input, bounds, Rect(bounds.left - 1, bounds.top - 1, bounds.right + 1, bounds.bottom + 1)))
        check(!policy.permits(input, Rect(0, 0, 0, 0), Rect(419, 197, 420, 198)))
        check(resolve(maps, window.copy(owner = own)) == null)
    }
    check(policy.input(main, null, own) == WindowPolicy.Input.UNKNOWN)
    val ime = active.copy(id = 10, type = Window.TYPE_INPUT_METHOD, owner = "com.android.inputmethod.latin")
    check(resolve(ime, maps, active) == maps.owner)
    check(resolve(maps, active.copy(id = 42)) == null)
    check(resolve(maps, active.copy(id = -1, owner = null)) == null)
    check(resolve(maps, main.copy(owner = null)) == null)
    check(resolve(maps, main.copy(owner = " ")) == null)
    check(resolve(maps, foreign.copy(owner = " ")) == null)
    check(resolve(maps, system.copy(type = 5)) == maps.owner)
    check(resolve(maps, maps.copy(id = 13, owner = "other.app")) == null)
    check(resolve(maps.copy(owner = "other.app"), active) != maps.owner)
    // Window lists can outlive the prompt view and its root during dismissal.
    for (window in listOf(prompt, prompt.copy(owner = null), prompt.copy(type = Window.TYPE_ACCESSIBILITY_OVERLAY),
            prompt.copy(type = Window.TYPE_APPLICATION, owner = null))) {
        check(policy.kind(window) == WindowPolicy.Kind.PROMPT)
        check(resolve(maps, window) == null)
    }
    check(resolve(maps, badge) == maps.owner)
}

private fun promptClearanceTimeout() {
    var now = 0L
    fun waitUntil(gone: Long) = SessionPolicy.awaitClearance({ now }, { now += it }) { now >= gone }
    check(!waitUntil(Defaults.PROMPT_GONE_MS))
    check(now == Defaults.PROMPT_GONE_MS)
    check(waitUntil(now + Defaults.SCREEN_POLL_MS))
}

fun main() {
    promptClearanceTimeout()
    mapsWindowStack()
    check(SessionPolicy.underlying(listOf("maps")) { false } == "maps")
    check(SessionPolicy.underlying(listOf("maps", "phone")) { it == "phone" } == "phone")
    check(SessionPolicy.underlying(listOf("maps", "phone")) { false } == null)
    check(SessionPolicy.underlying(emptyList<String>()) { true } == null)
    var scheduled = 0
    val refresh = AuditRefresh { scheduled++ }
    AuditChanges.observers.add(refresh)
    repeat(100) { AuditChanges.changed() }
    check(scheduled == 1)
    refresh.begin()
    repeat(100) { AuditChanges.changed() }
    check(scheduled == 1)
    refresh.complete()
    check(scheduled == 2)
    refresh.begin()
    refresh.complete()
    check(scheduled == 2)
    refresh.begin()
    refresh.request()
    refresh.close()
    refresh.complete()
    refresh.request() // a writer may still have the old observer
    check(scheduled == 2 && AuditChanges.observers.isEmpty())

    val grant = SessionGrant("friend", "notes", 100, 50)
    fun preview(action: String, vararg fields: Pair<String, String>) =
        SessionPolicy.preview(action, "notes", get = mapOf(*fields)::get)
    fun eligible(action: String, vararg fields: Pair<String, String>) =
        preview(action, *fields).eligible

    check(grant.covers("friend", "notes", true, 600099, 600049))
    check(!grant.covers("other", "notes", true, 101, 51))
    check(!grant.covers("friend", "mail", true, 101, 51))
    check(!grant.covers("friend", "notes", false, 101, 51))
    check(grant.remaining(600100, 51) == 0L)
    check(grant.remaining(101, 600050) == 0L)
    check(grant.remaining(99, 51) == 0L && grant.remaining(101, 49) == 0L)
    check(SessionGrant("friend", "notes", Long.MAX_VALUE, 1).remaining(Long.MAX_VALUE, 1) == 0L)
    check(!eligible(Cmd.DUMP, Extras.PACKAGE to "mail"))
    check(!SessionPolicy.preview(Cmd.DUMP, "com.pay.app") { null }.eligible)
    check("600100" in grant.snapshot() && "600050" in grant.snapshot())
    for (read in listOf(Cmd.DUMP, Cmd.FIND, Cmd.WAIT)) check(eligible(read))
    for (direction in listOf("up", "down")) check(eligible(Cmd.SCROLL, Extras.DIRECTION to direction))
    check(!eligible(Cmd.SCROLL))
    for (direction in listOf("left", "right", "", "invalid", "upward"))
        check(!eligible(Cmd.SCROLL, Extras.DIRECTION to direction))
    check(eligible(Cmd.GLOBAL, Extras.NAV to "back"))
    for (act in listOf(Cmd.LAUNCH, Cmd.SCREENSHOT, Cmd.SET_TEXT, Cmd.TAP, Cmd.CLICK, Cmd.SWIPE, Cmd.PACKAGES))
        check(!eligible(act))
    for (word in listOf("SEND", "delete", "Pay", "share", "purchase", "transfer", "power", "lock",
        "enviar", "borrar", "eliminar", "pagar", "comprar", "compartir", "transferir", "esborrar")) {
        check(!eligible(Cmd.FIND, Extras.QUERY to word))
        check(!eligible(Cmd.GLOBAL, Extras.NAV to word))
        check(!eligible(Cmd.SCROLL, Extras.DIRECTION to "up", Extras.QUERY to word))
        check(word in preview(Cmd.SET_TEXT, Extras.TEXT to word).text)
    }

    val edit = preview(Cmd.SET_TEXT, Extras.QUERY to "title", Extras.TEXT to "Hello there").text
    check(listOf("title", "Hello there", "notes", "Undo").all { it in edit })
    check("123456" !in preview(Cmd.SET_TEXT, Extras.TEXT to "123456").text)
    check("abc" !in preview(Cmd.SET_TEXT, Extras.QUERY to "password", Extras.TEXT to "abc").text)
    check("abc" !in SessionPolicy.maskIntent("uri: https://example.com/?token=abc"))
    check("unknown" in preview(Cmd.TAP).text)
    check("cannot be recalled" in preview(Cmd.SCREENSHOT).text)

    check(eligible(Cmd.FIND, Extras.QUERY to "clock shopping payment sender"))
    val mixed = preview(Cmd.SET_TEXT, Extras.URI to "token", Extras.QUERY to "shopping",
        Extras.TEXT to "buy milk token=abc then walk 4321 home").text
    check(listOf("buy milk", "shopping", "then walk", "home", "3 characters", "4 characters").all { it in mixed })
    check("abc" !in mixed && "4321" !in mixed)
    check("groceries" in preview(Cmd.SET_TEXT, Extras.URI to "token", Extras.TEXT to "groceries").text)
    check("unrelated" in preview(Cmd.SET_TEXT, Extras.QUERY to "token=abc", Extras.TEXT to "unrelated").text)
    for (field in listOf(Extras.TEXT, Extras.QUERY, Extras.URI, Extras.BY, Extras.MATCH, Extras.COMPONENT)) {
        check(!SessionPolicy.oversized(mapOf(field to "a".repeat(2000))::get))
        check(SessionPolicy.oversized(mapOf(field to "a".repeat(2001))::get))
    }
    val quoted = preview(Cmd.SET_TEXT, Extras.TEXT to "before token=\"two words\" after").text
    check("two" !in quoted && "words" !in quoted && "before" in quoted && "after" in quoted)
    check("delete" !in preview(Cmd.SET_TEXT, Extras.TEXT to "token=delete").text)
    check("shopping" in preview(Cmd.SET_TEXT, Extras.TEXT to "shopping").text)
    val intent = SessionPolicy.maskIntent("uri: https://me:pw@example.org/shopping/12345?access_token=abc&page=2024#top\ncomponent: com.key/.Login")
    check(listOf("https://", "example.org/shopping/12345", "page=2024#top", "com.key/.Login").all { it in intent })
    check("me:pw" !in intent && "abc" !in intent)
    val resolved = SessionPolicy.preview(Cmd.CLICK, "notes", "Enviar 1234",
        mapOf(Extras.BY to "id", Extras.MATCH to "exact", Extras.QUERY to "save")::get)
    check(listOf("Possible Enviar", "id", "exact", "save", "4 characters").all { it in resolved.text })
    check("1234" !in resolved.text)
    for (field in listOf("api_key", "authToken", "Enter password", "userAccessToken", "API key")) {
        check("hideMe" !in preview(Cmd.SET_TEXT, Extras.QUERY to field, Extras.TEXT to "hideMe").text)
        check("hideMe" !in SessionPolicy.preview(Cmd.SET_TEXT, "notes", "old",
            mapOf(Extras.TEXT to "hideMe")::get, listOf(field)).text)
    }
    for (field in listOf("api_key", "authToken", "API key", "userAccessToken", "client_secret"))
        check("hideMe" !in preview(Cmd.SET_TEXT, Extras.TEXT to "$field=hideMe").text)
    for (url in listOf("https://b/?authToken=hideMe", "https%3A%2F%2Fb%2F%3Fapi_key%3DhideMe",
            "https://b/?next=https://c/?password=hideMe"))
        check("hideMe" !in SessionPolicy.maskIntent("uri: https://a/?next=$url"))
    val old = SessionPolicy.preview(Cmd.SET_TEXT, "notes", "x".repeat(3000) + " Delete",
        mapOf(Extras.TEXT to "replace")::get)
    check("3007 characters" in old.text && "replace" in old.text && old.text.length < 500)
    check("irreversible" in old.text)
    val ancestor = SessionPolicy.preview(Cmd.CLICK, "notes", "Continue",
        mapOf(Extras.BY to "text", Extras.QUERY to "row")::get, listOf("row title", "Delete"))
    check(listOf("Continue", "row title", "Possible Delete").all { it in ancestor.text })
    val missing = preview(Cmd.CLICK, Extras.BY to "text", Extras.QUERY to "token=abc123").missingTarget()
    check(missing.unavailable && !missing.eligible)
    check("Activate" in missing.text && "hidden" in missing.text && "abc123" !in missing.text)

    val interrupted = SessionState()
    interrupted.grant = grant
    interrupted.pause()
    val pausedEpoch = interrupted.epoch
    interrupted.invalidate()
    check(interrupted.paused && interrupted.grant == null && interrupted.epoch !== pausedEpoch)

    val state = SessionState()
    state.grant = grant
    val before = state.epoch
    state.pause()
    check(state.paused && state.epoch !== before)
    state.resume("notes", 101, 51)
    check(!state.paused && state.grant === grant && state.epoch !== before)
    state.pause()
    state.resume("mail", 101, 51)
    check(state.grant == null)
    state.grant = grant
    state.pause()
    state.resume("notes", 600100, 51)
    check(state.grant == null)
    state.grant = grant
    state.stop()
    check(!state.paused && state.grant == null)
    state.grant = grant
    state.pause()
    state.kill()
    check(!state.paused && state.grant == null)

    // A scroll with a query answers with screen nodes, so the approval and the receipt say so.
    val found = preview(Cmd.SCROLL, Extras.DIRECTION to "down", Extras.QUERY to "battery")
    check(found.readsScreen && found.eligible)
    check("copy the matching screen text" in found.text && "keep a copy" in found.text)
    check("screen text" in SessionPolicy.shares(ActionClass.INTERACT, found.readsScreen))
    for (plain in listOf(preview(Cmd.SCROLL, Extras.DIRECTION to "down"),
        preview(Cmd.SCROLL, Extras.DIRECTION to "down", Extras.QUERY to ""),
        preview(Cmd.CLICK, Extras.BY to "text", Extras.QUERY to "battery"))) {
        check(!plain.readsScreen && "copy" !in plain.text)
        check("screen text" !in SessionPolicy.shares(ActionClass.INTERACT, plain.readsScreen))
    }
    for (read in listOf(Cmd.DUMP, Cmd.FIND, Cmd.WAIT)) check(preview(read).readsScreen)

    // The controls name the action, not its class.
    val acts = listOf(Cmd.TAP, Cmd.LONG_PRESS, Cmd.SWIPE, Cmd.CLICK, Cmd.SCROLL, Cmd.GLOBAL)
    check(acts.map { SessionPolicy.actionName(it) }.toSet().size == acts.size)
    check(SessionPolicy.actionName(Cmd.TAP) == "tap" && SessionPolicy.actionName(Cmd.SCROLL) == "scroll")
    check(SessionPolicy.actionName(Cmd.LONG_PRESS) == "long press")

    // Drags stay below top controls in portrait and landscape.
    check(SessionPolicy.scrollPath("up", 1000, 2000, null) == listOf(500, 500, 500, 1500))
    check(SessionPolicy.scrollPath("up", 1000, 2000, 300) == listOf(500, 500, 500, 1500))
    check(SessionPolicy.scrollPath("down", 1000, 2000, 900) == listOf(500, 1500, 500, 940))
    check(SessionPolicy.scrollPath("diagonal", 1000, 2000, null) == null)
    for ((w, h) in listOf(1080 to 2400, 2400 to 1080, 480 to 320)) {
        val bottom = h / 2 + h / 15
        for (direction in listOf("up", "down", "left", "right")) {
            val (x1, y1, x2, y2) = SessionPolicy.scrollPath(direction, w, h, bottom)!!
            check(y1 in bottom until h && y2 in bottom until h && x1 in 1 until w && x2 in 1 until w)
            check(maxOf(kotlin.math.abs(x2 - x1), kotlin.math.abs(y2 - y1)) >= h / 10)
        }
        val up = SessionPolicy.scrollPath("up", w, h, bottom)!!
        check(up[3] > up[1])
        check(SessionPolicy.scrollPath("up", w, h, 3 * h / 4) == null)
    }

    val receipt = Receipt("friend", 100)
    receipt.record("notes", ActionClass.READ, Cmd.DUMP, true)
    receipt.record("notes", ActionClass.READ, Cmd.FIND, true)
    val scrolls = Receipt("friend", 100)
    scrolls.record("notes", ActionClass.INTERACT, Cmd.SCROLL, false)
    check("screen text requests 0" in scrolls.summary())
    scrolls.record("notes", ActionClass.INTERACT, Cmd.SCROLL, true)
    check("screen text requests 1" in scrolls.summary() && "interact 2" in scrolls.summary())
    receipt.record("mail", ActionClass.SCREENSHOT, Cmd.SCREENSHOT, false)
    receipt.approvals++
    receipt.denials++
    receipt.failures++
    receipt.end = 200
    check(listOf("friend", "notes", "mail", "read 2", "Screenshots 1", "screen text requests 2", "Apps 2", "Actions requested 3", "Approvals 1",
        "denials 1", "failures 1", "Started", "Ended").all { it in receipt.summary() })
}
