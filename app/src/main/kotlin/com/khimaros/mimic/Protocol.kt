package com.khimaros.mimic

// the intent protocol: action names and extra keys shared by the receiver and
// (by documentation) the cli. keeping them in one place is the single source of
// truth for SKILL.md and the e2e tests.

// command short names. these are the surface-agnostic identifiers used by the
// Commands core, the rest paths (/v1/<cmd>), and the mcp tool names. the intent
// surface prefixes them to form action strings.
object Cmd {
    const val DUMP = "DUMP"
    const val FIND = "FIND"
    const val TAP = "TAP"
    const val LONG_PRESS = "LONG_PRESS"
    const val SWIPE = "SWIPE"
    const val CLICK = "CLICK"
    const val SET_TEXT = "SET_TEXT"
    const val GLOBAL = "GLOBAL"
    const val SCROLL = "SCROLL"
    const val WAIT = "WAIT"
    const val LAUNCH = "LAUNCH"
    const val SCREENSHOT = "SCREENSHOT"
    const val STATUS = "STATUS"
    const val PACKAGES = "PACKAGES"
    const val PAIR = "PAIR"
}

// the authorization class of each command. medium granularity: typing and screen
// capture are split from generic input because they are more sensitive. status and
// pair are exempt (no class) -- a client needs them to pair and check state. status
// still needs a token; only pair works without one.
object ActionClass {
    const val READ = "read"
    const val INTERACT = "interact"
    const val TYPE = "type"
    const val LAUNCH = "launch"
    const val SCREENSHOT = "screenshot"
    const val PACKAGES = "packages"

    private val MAP = mapOf(
        Cmd.DUMP to READ, Cmd.FIND to READ, Cmd.WAIT to READ,
        Cmd.TAP to INTERACT, Cmd.LONG_PRESS to INTERACT, Cmd.SWIPE to INTERACT,
        Cmd.CLICK to INTERACT, Cmd.GLOBAL to INTERACT, Cmd.SCROLL to INTERACT,
        Cmd.SET_TEXT to TYPE,
        Cmd.LAUNCH to LAUNCH,
        Cmd.SCREENSHOT to SCREENSHOT,
        Cmd.PACKAGES to PACKAGES,
    )

    // null means the command is exempt from authorization.
    fun of(cmd: String): String? = MAP[cmd]

    // a human verb for the prompt ("<client> wants to <verb> <app>").
    fun verb(cls: String): String = when (cls) {
        READ -> "read the screen of"
        INTERACT -> "control"
        TYPE -> "type into"
        LAUNCH -> "launch"
        SCREENSHOT -> "screenshot"
        PACKAGES -> "list installed apps"
        else -> cls
    }
}

object Actions {
    // as in the manifest: ${applicationId}.action.
    const val PREFIX = "${BuildConfig.APPLICATION_ID}.action."

    const val DUMP = PREFIX + Cmd.DUMP
    const val FIND = PREFIX + Cmd.FIND
    const val TAP = PREFIX + Cmd.TAP
    const val LONG_PRESS = PREFIX + Cmd.LONG_PRESS
    const val SWIPE = PREFIX + Cmd.SWIPE
    const val CLICK = PREFIX + Cmd.CLICK
    const val SET_TEXT = PREFIX + Cmd.SET_TEXT
    const val GLOBAL = PREFIX + Cmd.GLOBAL
    const val SCROLL = PREFIX + Cmd.SCROLL
    const val LAUNCH = PREFIX + Cmd.LAUNCH
    const val PAIR = PREFIX + Cmd.PAIR
    const val STATUS = PREFIX + Cmd.STATUS

    fun shortName(action: String?): String = (action ?: "").removePrefix(PREFIX)
}

// the host surface (rest + mcp) binds loopback, or a vpn tunnel address (see Net).
object Host {
    const val ADDR = "127.0.0.1"
    const val PORT = 8473
    // how often the listener is rechecked against the live interfaces while a vpn
    // address is chosen, for changes android does not report (see HostService).
    const val BIND_RECHECK_MS = 5_000L
    const val TOKEN_HEADER = "x-mimic-token"
    const val PAIR_PATH = "/pair"
    // request limits, applied before the token check. far above any real command. the head is
    // the request line and all headers together, line breaks included.
    const val MAX_BODY_BYTES = 1 shl 20
    const val MAX_HEAD_BYTES = 32 * 1024
    const val MAX_HEADERS = 100
    // the same for a pairing request, whose body is not only read but also parsed without a token.
    // a code and the longest label need far less, however they are escaped.
    const val MAX_PAIR_BYTES = 4_096
    const val MAX_PAIR_FIELDS = 8

    // how long a request may take to come in: without a byte, and in all, from when a worker
    // starts to read it. nothing else is limited by these: a request that was read may wait
    // for the user's answer as long as Defaults.PROMPT_TIMEOUT_HTTP_MS says.
    const val READ_IDLE_MS = 5_000L
    const val READ_TOTAL_MS = 10_000L
    // how long the client may take to accept the response.
    const val WRITE_TIMEOUT_MS = 30_000L

    // requests served at the same time, and connections that wait for that, and how long they
    // may. whoever has waited for that long gets a 503, and so does whoever does not fit, as long
    // as there are not too many of those (see MAX_REFUSING).
    const val WORKERS = 6
    const val MAX_QUEUED = 12
    const val QUEUE_MAX_MS = 10_000L
    // of one client. fewer than WORKERS, so that one that waits for approvals leaves room.
    const val MAX_CLIENT_REQUESTS = 3
    // open connections from one address of the vpn, with or without a token, being served or
    // waiting. fewer than WORKERS, so that no single peer can take all of them: the rest is
    // always left to others. more than MAX_CLIENT_REQUESTS, since a peer may have two clients.
    // all apps on the device share the loopback address, so it is not limited by this. the
    // server listens on one address only, so loopback never competes with peers.
    const val MAX_PEER_CONNECTIONS = 4
    // how long a thread that tells those who waited too long is kept for the next one.
    const val EXPIRERS_IDLE_MS = 5_000L
    // connections that are being told that there is no room for them; more are just closed.
    const val REFUSERS = 4
    const val MAX_REFUSING = 16
    const val REFUSE_DRAIN_MS = 500

    const val MCP_PROTOCOL = "2025-06-18"
    const val SERVER_NAME = "mimic"

    // single source of truth: app/build.gradle.kts defaultConfig.versionName.
    val VERSION: String = BuildConfig.VERSION_NAME
}

object Extras {
    const val TOKEN = "token"

    // view shaping
    const val FORMAT = "format"        // tree | flat | compact
    const val FILTER = "filter"        // interactive | text | visible | all (comma-combinable, ANDed)
    const val MAX_DEPTH = "max_depth"
    const val PACKAGE = "package"
    const val FIELDS = "fields"        // comma-separated subset of NODE_FIELDS

    // query (FIND, and target of CLICK / SET_TEXT)
    const val BY = "by"                // text | id | class | desc
    const val QUERY = "query"
    const val MATCH = "match"          // exact | contains | regex

    // wait (and launch --wait): poll until present / foreground
    const val TIMEOUT = "timeout"      // seconds (float)
    const val WAIT = "wait"            // launch: block until the app is foreground

    // scroll: a swipe in a direction, optionally repeated until a query matches
    const val DIRECTION = "direction"  // up | down | left | right (content reveal)
    const val STEPS = "steps"          // scroll cap (with query) / count (without)
    const val SKIP_VISIBLE = "skip_visible"  // ignore matches already on screen

    // gestures
    const val X = "x"
    const val Y = "y"
    const val X2 = "x2"
    const val Y2 = "y2"
    const val DURATION = "duration"

    // misc
    const val TEXT = "text"            // SET_TEXT payload
    const val NAV = "nav"              // GLOBAL: back | home | recents | notifications
    const val CODE = "code"            // PAIR: 6-digit one-time pairing code
    const val LABEL = "label"          // PAIR: optional client label (e.g. hostname)
    const val ID = "id"                // a token's short handle (revoke/identify)
    const val KIND = "kind"            // a token's kind: paired | legacy

    // PACKAGES
    const val FUZZY = "fuzzy"           // approximate (edit-distance) match

    // LAUNCH: at least one of these
    const val COMPONENT = "component"  // "pkg/.Activity"
    const val ACTION = "action"        // an intent action
    const val URI = "uri"              // data uri (with action, or ACTION_VIEW)

    // SCREENSHOT: format reuses FORMAT (png | jpeg)
    const val QUALITY = "quality"      // jpeg quality 1-100
    const val SCALE = "scale"          // downscale factor 0-1
}

object Defaults {
    const val FORMAT = "tree"
    const val FILTER = "all"
    const val MATCH = "contains"
    const val MAX_DEPTH = -1           // unlimited
    const val TAP_DURATION_MS = 50L
    const val LONG_PRESS_DURATION_MS = 600L
    const val SWIPE_DURATION_MS = 300L
    // the longest gesture a client may ask for; android's own limit is a minute. no prompt can
    // come up during one, so it is kept short.
    const val GESTURE_MAX_MS = 8_000L
    // how long after its own duration android may take to say that a gesture has ended.
    const val GESTURE_MARGIN_MS = 3_000L
    // how long a gesture waits for another one, or for a prompt that is just coming up.
    const val GESTURE_WAIT_MS = 3_000L
    // as the time by which a command's gestures have to have ended: none (http and mcp).
    const val NO_DEADLINE = Long.MAX_VALUE
    const val SCREENSHOT_TIMEOUT_MS = 5_000L

    // how long to wait for android to say which apps are on screen (it may not know during
    // a transition), and for an answered prompt to leave the screen.
    const val SCREEN_KNOWN_MS = 500L
    const val PROMPT_GONE_MS = 1_000L
    const val SCREEN_POLL_MS = 50L

    // a gesture whose checks the windows changed under is checked again, this many times in all.
    const val GESTURE_TRIES = 3

    // a screenshot during which the windows changed is thrown away, and taken again, this
    // many times in all. the pauses let android tell of a change (more than the
    // notificationTimeout in accessibility_service_config.xml), and allow another one.
    const val SCREENSHOT_TRIES = 3
    const val SCREEN_EVENTS_MS = 200L
    const val SCREENSHOT_RETRY_MS = 1_100L

    // requests per second that a client may make, over all surfaces together, and how many at
    // once after a pause (see Limits).
    const val RATE_PER_S = 10.0
    const val RATE_BURST = 40.0
    // broadcasts that wait for the one before them.
    const val INTENTS_MAX_QUEUED = 16

    // the longest intent, as text, that the approval prompt takes. it is never cut short.
    const val INTENT_SHOWN_MAX = 2_000

    // wait / launch --wait: poll the active window until a match (or the app comes
    // to the foreground), or the timeout. capped so a long wait cannot exceed the
    // intents broadcast window (the receiver clamps to WAIT_INTENTS_MAX_S); the
    // localhost surfaces allow up to WAIT_MAX_MS.
    const val WAIT_TIMEOUT_S = 10.0
    const val WAIT_POLL_MS = 300L
    const val WAIT_MAX_MS = 60_000L
    const val WAIT_INTENTS_MAX_S = 8.0

    // scroll: each drag spans this fraction of the screen, centered, so it stays
    // clear of the edge gestures (back/notification) and -- being well under one
    // viewport -- leaves consecutive screens overlapping, so no row is skipped. the
    // drag ends with a brief HOLD (finger still before lifting) so it releases at
    // ~zero velocity and the list does not fling past content; because the hold,
    // not the speed, suppresses the fling, the drag itself can be quick. in a
    // scroll-until-found we let each step settle, then treat an unchanged screen as
    // the end; the search is also capped at MAX_STEPS so it cannot loop forever.
    const val SCROLL_FRACTION = 0.5
    const val SCROLL_DURATION_MS = 250L
    const val SCROLL_HOLD_MS = 130L
    const val SCROLL_SETTLE_MS = 300L
    // a scroll-until-found waits up to this long for the tree to reflect a drag
    // before concluding the content did not move (the end). polling adapts to the
    // device's actual settle time -- a fixed delay is too short under load.
    const val SCROLL_CHANGE_WINDOW_MS = 1_200L
    const val SCROLL_MAX_STEPS = 30
    const val SCREENSHOT_QUALITY = 90
    const val SCREENSHOT_FORMAT = "png"

    // pairing: an explicit "start pairing" opens a time-boxed window; a code is
    // valid only inside it, only once, and only for a bounded number of attempts.
    const val PAIRING_WINDOW_MS = 2 * 60_000L
    const val CODE_ATTEMPTS = 5
    const val LABEL_MAX = 64           // characters in the label that a client pairs with
    const val TOKEN_BYTES = 24         // per-client secret
    const val TOKEN_ID_BYTES = 16      // non-secret handle, 32 hex chars; opaque to clients

    // how long a token works after it was made, or renewed by the user.
    const val TOKEN_LIFETIME_MS = 30L * 24 * 60 * 60_000
    // an end that is further away than TOKEN_LIFETIME_MS and this means that the device's clock is
    // wrong now, or was then. nobody knows how old the token is, so it does not work.
    const val CLOCK_SLACK_MS = 24L * 60 * 60_000
    // how often the latest time that was seen is saved (see WallClock), and how far behind it the
    // clock may be. keep the original 23-hour limit even with durable restart coverage.
    const val CLOCK_SAVE_MS = 30 * 60_000L
    const val CLOCK_BACK_MS = CLOCK_SLACK_MS - 2 * CLOCK_SAVE_MS
    // how long a token that the ui has copied stays on the clipboard. a pairing code stays for as
    // long as it can be used.
    const val TOKEN_COPY_MS = 60_000L

    // a token's kind, recorded for display and provenance.
    const val KIND_PAIRED = "paired"   // minted by redeeming a one-time code
    const val KIND_LEGACY = "legacy"   // minted in the gui for manual config

    // authorization: per-token mode and how long a request waits for an approval
    // prompt before giving up (kept under the intents broadcast window so `am`
    // does not anr; longer for the localhost surfaces a client holds open).
    const val MODE_ASK = "ask"             // prompt on unknown (class, app)
    const val MODE_ALLOW_ALL = "allow_all" // allow unknown pairs, subject to intent and cap prompts
    // After 15 minutes of continuous keep-awake use, the next eligible interactive
    // action requires phone approval even under `allow_all` or with approvals off.
    // The cap survives restart. A cap-only answer applies once and saves no rule.
    // HTTP and MCP wait up to 120 seconds, intents up to 8 seconds.
    // Authenticated status reports the caller’s `keep_awake.active` and `remaining_ms`.
    // the localhost surfaces hold the request open long enough for a human to
    // answer the prompt, so the one call returns the real allow/deny result.
    // intents is capped under the ~10s broadcast window to avoid an anr. both cover the wait
    // for other requests' prompts and commands as well as the prompt itself.
    const val PROMPT_TIMEOUT_HTTP_MS = 120_000L
    const val PROMPT_TIMEOUT_INTENTS_MS = 8_000L
    // a prompt that could stay up for less than this is not shown: nobody could read it.
    const val PROMPT_MIN_MS = 2_000L
    // from the arrival of a broadcast. a gesture is dispatched only if it and
    // GESTURE_MARGIN_MS fit in what is left. the rest of android's ~10s is for the reply.
    const val INTENTS_WINDOW_MS = 9_000L
}

// the full set of serializable node attributes; the caller may request a subset
// via the `fields` extra. "children" is only meaningful in tree format. "label"
// is the node's name -- its own text/desc, else the text borrowed from its
// descendants when it is something you can act on.
val NODE_FIELDS = listOf(
    "class", "text", "desc", "label", "id", "bounds", "center", "actions", "children",
)

// the compact columns when the caller does not choose `fields`:
// "cx,cy<TAB>class<TAB>label<TAB>id" -- everything needed to tap, nothing else.
val COMPACT_FIELDS = listOf("center", "class", "label", "id")
