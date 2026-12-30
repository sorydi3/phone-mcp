package com.khimaros.mimic

object BuildConfig {
    const val APPLICATION_ID = "fixture"
    const val VERSION_NAME = "fixture"
}

fun main() {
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

    val receipt = Receipt("friend", 100)
    receipt.record("notes", ActionClass.READ, Cmd.DUMP)
    receipt.record("notes", ActionClass.READ, Cmd.FIND)
    receipt.record("mail", ActionClass.SCREENSHOT, Cmd.SCREENSHOT)
    receipt.approvals++
    receipt.denials++
    receipt.failures++
    receipt.end = 200
    check(listOf("friend", "notes", "mail", "read 2", "Screenshots 1", "dumps 1", "Approvals 1",
        "denials 1", "failures 1", "Started", "Ended").all { it in receipt.summary() })
}
