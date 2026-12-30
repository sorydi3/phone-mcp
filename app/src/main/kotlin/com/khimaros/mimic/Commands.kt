package com.khimaros.mimic

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import android.util.Base64
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

// the surface-agnostic command core. the intent receiver, the rest endpoint, and
// the mcp endpoint all parse their own transport, then call run() with a uniform
// string-keyed getter. it returns a structured Result; each surface formats and
// transports it. authentication is handled by the transports, not here.
object Commands {
    // Invalid MCP arguments must be recorded without ever authorizing the action.
    fun invalidCall(ctx: Context, record: TokenStore.Record, permit: Access.Permit, action: String) {
        permit.check()
        AuditLog.Command(ctx, record, permit.via(), action, Defaults.NO_DEADLINE).log(AuditLog.INVALID)
    }


    // late: nothing was done, only because there was too little time left for it. clients are told
    // that by error alone; runGuarded goes by it.
    data class Result(val ok: Boolean, val data: Any?, val error: String?, val late: Boolean = false) {
        // binary payloads (screenshot bytes) are base64-encoded for json consumers;
        // transports that can send bytes directly (http) check for ByteArray first.
        fun toJson(): JSONObject = JSONObject().put("ok", ok).also { o ->
            when (val d = data) {
                null -> {}
                is ByteArray -> o.put("data", Base64.encodeToString(d, Base64.NO_WRAP))
                else -> o.put("data", d)
            }
            error?.let { o.put("error", it) }
        }
    }

    private const val LATE_ERROR = "too little time is left to run this; run it again, or use http"

    private fun ok(data: Any?) = Result(true, data, null)
    private fun fail(message: String, late: Boolean = false) = Result(false, null, message, late)

    // run a short-named command (see Cmd). `get` resolves named arguments to
    // strings (intent extras, query params, json fields). bad arguments come back as
    // a failed Result, including ones android refuses (an overlong gesture is an
    // IllegalStateException). an interrupt is not caught: it means stop. launch is not
    // here: it runs only on the target it was authorized for (see runGuarded). app is the one
    // that a command on the screen was authorized for: each read and act is refused unless
    // that app is in front right then, and none is without one. endBy (SystemClock.uptimeMillis)
    // is when its gestures have to have ended. if that left no time for the first of them, the
    // Result is late. OutOfTime gets here only then: scrolls catch it, and know how far they got.
    fun run(
        ctx: Context, action: String, get: (String) -> String?, app: String = "", endBy: Long = Defaults.NO_DEADLINE,
    ): Result = try {
        when (action) {
            Cmd.STATUS -> ok(status(ctx))
            Cmd.PACKAGES -> packages(ctx, get)   // package listing does not need the mimic service
            else -> withService { service -> dispatch(service, app, action, get, endBy) }
        }
    } catch (e: MimicService.OutOfTime) {
        fail(e.message ?: LATE_ERROR, late = true)
    } catch (e: RuntimeException) {
        fail(e.message ?: "bad arguments")
    }

    // Authorization wrapper around run(). Only status is exempt. For other commands it
    // checks saved denials and the live client/app session, asking for anything
    // outside that scope and waiting until promptBy (SystemClock.uptimeMillis), which counts the
    // time in line behind other requests too. a command is admitted in a
    // commit right before it runs, after any wait for approval. that commit goes by the
    // client's token, mode, and grants as they are then, not as they were when the
    // token was matched. if the request or its client was revoked by then, this throws
    // Access.Revoked and nothing runs. a command already admitted counts as started.
    // permit must be the client's own (see Access.Permit.forClient).
    //
    // a launch is resolved once, here. the app it resolves to is the one that is
    // authorized, shown in the prompt and started. Every launch requires one-time approval.
    //
    // what is decided goes into the audit log. a command that needs permission and is let
    // through is on disk there before it runs, and does not run if that fails (AuditLog.ERROR).
    // writing takes a while, so the decision is then made once more, and no command starts
    // after endBy, whichever it is. a gesture has to end by then, so it may be too late although it
    // was let through (Result.late). either way it is logged as expired, and an approval for it is
    // not remembered (see ask). a refusal stands whether it is logged or not. so does
    // status, which gives nothing of the screen or the apps away, and which a client needs to
    // see what is wrong. anything that is no command at all is refused here, and logged.
    fun runGuarded(
        ctx: Context,
        action: String,
        get: (String) -> String?,
        record: TokenStore.Record,
        promptBy: Long,
        permit: Access.Permit,
        endBy: Long = Defaults.NO_DEADLINE,
    ): Result {
        val entry = AuditLog.Command(ctx, record, permit.via(), action, endBy)
        var receipt: Receipt? = null
        var succeeded = false
        var deniedRequest = false
        val inTime = { start: () -> Result ->
            if (SystemClock.uptimeMillis() < endBy) {
                start().also { if (it.late) entry.expired() }
            } else {
                entry.expired()
                fail(LATE_ERROR)
            }
        }
        try {
            val cls = ActionClass.of(action)
            if (cls == null) {
                permit.check()
                if (action != Cmd.STATUS) {
                    entry.log(AuditLog.INVALID)
                    return fail("unknown command: $action")
                }
                entry.log(AuditLog.EXEMPT)
                // with when the client's own token expires, so that it can tell its user in time.
                return inTime { run(ctx, action, get).also { (it.data as? JSONObject)?.put("token_expires", record.expires)?.put("keep_awake", KeepAwake.status(record.id)) } }
            }
            if (MimicService.instance == null && cls == ActionClass.PACKAGES) {
                entry.log(AuditLog.NOT_ASKED)
                return fail("permission_required: enable the Phone MCP accessibility service to approve")
            }
            if (permit.commit { Sessions.paused() || !permit.sessionCurrent() }) {
                entry.log(AuditLog.DENIED)
                return fail("paused: session interrupted")
            }
            val selector = action == Cmd.SET_TEXT || action == Cmd.CLICK && (get(Extras.BY) ?: "coords") != "coords"
            var control: NodeTree.Control? = null
            // both ask android, so before the commit.
            val launch = try {
                if (action == Cmd.LAUNCH) resolveLaunch(ctx, get) else null
            } catch (e: RuntimeException) {
                permit.check()
                entry.refused(e)
                return fail(e.message ?: "bad arguments")
            }
            if (SessionPolicy.oversized(get)) {
                entry.log(AuditLog.DENIED)
                return fail("Value too long for approval (maximum 2000 characters)")
            }
            // before anything the user has allowed counts, and before they are asked. what runs
            // checks again (see start and MimicService): waiting for an answer takes a while.
            val target = try {
                (launch?.target ?: targetOf(cls)).also {
                    entry.target = it
                    requireUnblocked(ctx, cls, it)
                    if (selector && it == ctx.packageName) throw Blocklist.Refused(Blocklist.OWN_ERROR)
                }
            } catch (e: Blocklist.Refused) {
                permit.check()
                entry.refused(e)
                return fail(if (e.message == Blocklist.PASSWORD_ERROR) Blocklist.VERIFY_ERROR else e.message ?: Blocklist.ERROR)
            } catch (_: RuntimeException) {
                entry.log(AuditLog.DENIED)
                return fail("cannot verify target")
            }
            val preview = SessionPolicy.preview(action, target, get)
            val unlockedAtRequest = KeepAwake.unlocked()
            val attempt = permit.commit {
                val scope = Sessions.grant()
                if (!unlockedAtRequest || !KeepAwake.interactive() ||
                    (onScreen(cls) && scope?.client == record.id && target != scope.app)) {
                    Sessions.pause()
                    return@commit null
                }
                if (!permit.sessionCurrent() || Sessions.paused()) throw Access.Revoked()
                Sessions.pending(record.id, record.label)
            }
            if (attempt == null) {
                entry.log(AuditLog.DENIED)
                return fail("paused: unlock and resume on the phone")
            }
            receipt = attempt
            var approved = false
            var barrier: Any? = null
            val stillAllowed = {
                val unlocked = KeepAwake.unlocked()
                permit.commit {
                    if (!Sessions.owns(attempt) || SystemClock.uptimeMillis() >= endBy) return@commit false
                    if (!permit.sessionCurrent() || Sessions.paused() || !unlocked || !KeepAwake.interactive()) {
                        if (permit.sessionCurrent()) Sessions.pause()
                        false
                    } else if (approved) {
                        val client = TokenStore.current(ctx, record) ?: throw Access.Revoked()
                        permit.approvalStanding()() &&
                            Permissions.decision(ctx, client.id, client.mode, cls, target) != Permissions.Decision.DENY
                    } else Sessions.grant()?.covers(record.id, target, preview.eligible,
                        System.currentTimeMillis(), SystemClock.elapsedRealtime()) == true
                }
            }
            val command = {
                permit.commit {
                    if (!permit.sessionCurrent() || Sessions.paused() ||
                        (!approved && !Sessions.owns(attempt))) throw Access.Revoked()
                    Sessions.admit(attempt, target, cls, action, preview.readsScreen)
                }
                MimicService.instance?.refreshControls()
                val foreground = MimicService.instance?.settledForeground()
                if (onScreen(cls) && foreground != target) Sessions.pause()
                val previous = foreground?.takeIf {
                    launch != null && it != target && it != ctx.packageName && !Blocklist.blocks(ctx, it)
                }
                if (!stillAllowed()) fail("paused or approval expired") else {
                    val ticket = KeepAwake.begin(record.id, permit, cls, action, barrier)
                    try {
                        Sessions.guarded(stillAllowed) {
                            Sessions.expect(control)
                            val result = if (launch != null) start(ctx, launch, get) else run(ctx, action, get, target, endBy)
                            if (result.ok && (cls in setOf(ActionClass.READ, ActionClass.SCREENSHOT, ActionClass.PACKAGES) ||
                                    action == Cmd.SCROLL)) {
                                if (!stillAllowed()) return@guarded fail(Blocklist.PAUSED_ERROR)
                                permit.guardResponse {
                                    permit.sessionCurrent() && !Sessions.paused() && Sessions.owns(attempt) &&
                                        KeepAwake.interactive() && (approved || Sessions.grant()?.covers(
                                            record.id, target, preview.eligible, System.currentTimeMillis(),
                                            SystemClock.elapsedRealtime()) == true)
                                }
                            }
                            if (result.ok && launch != null) Access.exclusive {
                                attempt.previousApp = previous
                                AuditChanges.changed()
                            }
                            succeeded = result.ok
                            result
                        }
                    } finally {
                        KeepAwake.finish(ticket, succeeded)
                    }
                }
            }
            val admitted = { inTime(command) }
            var capOnly = false
            val decide = {
                val unlocked = AwakeLease.interactive(cls) && KeepAwake.unlocked()
                permit.commit {
                    if (!permit.sessionCurrent() || Sessions.paused()) throw Access.Revoked()
                    val client = TokenStore.current(ctx, record) ?: throw Access.Revoked()
                    val rule = Permissions.decision(ctx, client.id, client.mode, cls, target)
                    val scope = Sessions.grant()
                    val decided = when {
                        rule == Permissions.Decision.DENY -> rule
                        scope?.covers(client.id, target, preview.eligible, System.currentTimeMillis(),
                            SystemClock.elapsedRealtime()) == true -> Permissions.Decision.ALLOW
                        else -> Permissions.Decision.ASK
                    }
                    // A keep-awake cap requires fresh one-time consent even inside a session.
                    barrier = KeepAwake.barrier(cls, unlocked)
                    capOnly = barrier != null
                    val mustAsk = capOnly ||
                        (launch != null && launch.intent != null && launch.shown != null)
                    if (mustAsk && decided == Permissions.Decision.ALLOW) Permissions.Decision.ASK else decided
                }
            }
            fun resolvePreview(service: MimicService): SessionPolicy.Preview {
                if (!selector) return preview
                val matched = try {
                    service.preflight(target, action, get)
                } catch (_: RuntimeException) { null } ?: return preview.missingTarget()
                val details = matched.details()
                if (action == Cmd.CLICK && (matched.label.length > 2000 || details.any { it.length > 2000 })) return preview.missingTarget()
                control = matched
                return SessionPolicy.preview(action, target, matched.label, get, details)
            }
            val initial = decide()
            if (initial != Permissions.Decision.DENY && !selector && onScreen(cls)) {
                try {
                    MimicService.instance?.preflight(target, action, get)
                } catch (e: Blocklist.Refused) {
                    permit.check()
                    entry.refused(e)
                    return fail(if (e.message == Blocklist.PASSWORD_ERROR) Blocklist.VERIFY_ERROR else e.message ?: Blocklist.ERROR)
                } catch (_: RuntimeException) {
                    entry.log(AuditLog.DENIED)
                    return fail(Blocklist.VERIFY_ERROR)
                }
            }
            // no else: a decision that is not named here must not compile, let alone run.
            fun follow(decision: Permissions.Decision, allowed: () -> Result): Result = when (decision) {
                Permissions.Decision.ALLOW -> allowed()
                Permissions.Decision.DENY -> {
                    entry.log(AuditLog.DENIED)
                    deniedRequest = true
                    denied(ctx, cls, target)
                }
                Permissions.Decision.ASK -> {
                    ask(ctx, record, cls, target, launch?.shown, promptBy, permit, entry, endBy, capOnly,
                        attempt, { deniedRequest = true }, ::resolvePreview) { approved = true; command() }
                }
            }
            return follow(initial) {
                if (entry.log(AuditLog.ALLOWED)) follow(decide(), admitted) else fail(AuditLog.ERROR)
            }
        } catch (e: Access.Revoked) {
            entry.log(AuditLog.REVOKED)
            throw e
        } finally {
            if (!succeeded) Access.exclusive {
                receipt?.let {
                    if (deniedRequest) it.denials++ else it.failures++
                    AuditChanges.changed()
                }
            }
        }
    }

    private fun onScreen(cls: String): Boolean = cls != ActionClass.LAUNCH && cls != ActionClass.PACKAGES

    // the target itself, since it is named in the prompt and in errors: it may have been in
    // front when it was looked up, and be gone from the screen by now. then all that is on
    // screen.
    private fun requireUnblocked(ctx: Context, cls: String, target: String) {
        if (Blocklist.blocks(ctx, target)) throw Blocklist.Refused(Blocklist.ERROR)
        if (cls == ActionClass.INTERACT || cls == ActionClass.TYPE) MimicService.instance?.requireTouchable(target)
        else if (onScreen(cls)) MimicService.instance?.requireAllowed(target)
    }

    private fun ask(
        ctx: Context, record: TokenStore.Record, cls: String, target: String, shown: String?, promptBy: Long,
        permit: Access.Permit, entry: AuditLog.Command, endBy: Long, capOnly: Boolean,
        receipt: Receipt, onDenied: () -> Unit,
        resolve: (MimicService) -> SessionPolicy.Preview, command: () -> Result,
    ): Result {
        val service = MimicService.instance
        if (service == null) {
            entry.log(AuditLog.NOT_ASKED)
            return fail("permission_required: enable the Phone MCP accessibility service to approve")
        }
        val stands = permit.approvalStanding()
        val epoch = permit.commit { Sessions.epoch() }
        // kept until the approved command has ended, or the next request's prompt would come
        // up over the app that it is for.
        if (!permit.await { service.takePromptTurn(promptBy) }) {
            entry.log(AuditLog.NOT_ASKED)
            return fail(Blocklist.BUSY_ERROR)
        }
        try {
            val deniedNow = permit.commit {
                val client = TokenStore.current(ctx, record) ?: throw Access.Revoked()
                if (!permit.sessionCurrent() || Sessions.paused()) throw Access.Revoked()
                Permissions.decision(ctx, client.id, client.mode, cls, target) == Permissions.Decision.DENY
            }
            if (deniedNow) {
                onDenied()
                entry.log(AuditLog.DENIED)
                return denied(ctx, cls, target)
            }
            val detail = resolve(service)
            // blocks until the user answers the on-device prompt or the window closes.
            val outcome = try {
                permit.await { service.promptPermission(record.label, record.id, cls, target, shown, promptBy, permit, capOnly, detail) }
            } catch (e: Blocklist.Refused) {
                permit.check()
                entry.refused(e)
                return fail(e.message ?: Blocklist.ERROR)
            }
            if (outcome == null) {
                entry.log(AuditLog.NO_ANSWER)
                return fail("permission_required: approval timed out or was cancelled. Retry the request to ask again.")
            }
            if (!outcome.allowed) {
                onDenied()
                entry.log(AuditLog.USER_DENIED, outcome.scope)
                return denied(ctx, cls, target)
            }
            if (detail.unavailable) {
                entry.log(AuditLog.REFUSED)
                return fail(Blocklist.VERIFY_ERROR)
            }
            val grant = if (shown == null && !capOnly && detail.eligible && outcome.scope == Permissions.Scope.SESSION)
                SessionGrant(record.id, target, System.currentTimeMillis(), SystemClock.elapsedRealtime()) else null
            val cleared = permit.await { service.awaitPromptGone() }
            if (!cleared && (cls == ActionClass.INTERACT || cls == ActionClass.TYPE)) {
                entry.log(AuditLog.REFUSED)
                return fail(Blocklist.CLEARANCE_ERROR)
            }
            if (!entry.log(AuditLog.APPROVED, outcome.scope)) return fail(AuditLog.ERROR)
            val inTime = permit.commit {
                if (!stands() || !permit.sessionCurrent() || Sessions.paused()) throw Access.Revoked()
                receipt.approvals++
                AuditChanges.changed()
                SystemClock.uptimeMillis() < endBy
            }
            if (!inTime) {
                entry.expired()
                return fail(LATE_ERROR)
            }
            val result = command()
            if (result.late) entry.expired()
            if (result.ok && !result.late && grant != null) {
                if (service.settledForeground() != target) {
                    Sessions.pause()
                    return result
                }
                permit.check()
                Sessions.save(grant, receipt, epoch, stands)
                service.refreshControls()
            }
            return result
        } finally {
            service.endPromptTurn()
        }
    }

    // the target may have been blocked since it was checked, and a blocked app is not named.
    private fun denied(ctx: Context, cls: String, target: String): Result =
        if (Blocklist.blocks(ctx, target)) fail(Blocklist.ERROR)
        else fail("permission_denied: not allowed to ${ActionClass.verb(cls)} ${targetLabel(target)}")

    // the app a request other than launch acts on: the foreground app for screen reads
    // and input, all apps for the package listing. throws Blocklist.Refused if android
    // cannot tell which app is in front, or while a prompt is up: the prompt is in front
    // then, and would pass for mimic's own screen.
    private fun targetOf(cls: String): String = when (cls) {
        ActionClass.PACKAGES -> Permissions.TARGET_ANY
        else -> MimicService.instance?.front() ?: "(screen)"
    }

    private fun targetLabel(target: String): String =
        if (target == Permissions.TARGET_ANY) "any app" else target

    fun status(ctx: Context): JSONObject = JSONObject()
        .put("service_enabled", MimicService.isEnabled())
        .put("paired", TokenStore.isPaired(ctx))
        .put("tokens", TokenStore.count(ctx))
        .put("pairing", TokenStore.pairingActive(System.currentTimeMillis()))
        .put("intents", AppState.intents(ctx))
        .put("http", AppState.http(ctx))
        .put("mcp", AppState.mcp(ctx))
        // where the server listens now (null if it does not), and the saved choice,
        // which differs while the server has fallen back to loopback.
        .put("bind", HostService.boundAddress ?: JSONObject.NULL)
        .put("bind_saved", AppState.bindAddress(ctx))
        .put("require_auth", AppState.requireAuth())
        .put("require_approval", AppState.requireApproval(ctx))
        .put("port", Host.PORT)

    private inline fun withService(block: (MimicService) -> Result): Result {
        val service = MimicService.instance ?: return fail("accessibility service not enabled")
        return block(service)
    }

    private fun dispatch(
        service: MimicService, app: String, action: String, get: (String) -> String?, endBy: Long,
    ): Result = when (action) {
        Cmd.DUMP, Cmd.FIND -> view(service, app, action, get)
        Cmd.TAP -> performed(service.tap(app, int(get, Extras.X), int(get, Extras.Y), dur(get, Defaults.TAP_DURATION_MS), endBy))
        Cmd.LONG_PRESS -> performed(service.longPress(app, int(get, Extras.X), int(get, Extras.Y), dur(get, Defaults.LONG_PRESS_DURATION_MS), endBy))
        Cmd.SWIPE -> performed(service.swipe(app, int(get, Extras.X), int(get, Extras.Y), int(get, Extras.X2), int(get, Extras.Y2), dur(get, Defaults.SWIPE_DURATION_MS), endBy))
        Cmd.CLICK -> click(service, app, get, endBy)
        Cmd.SET_TEXT -> setText(service, app, get)
        Cmd.GLOBAL -> performed(service.globalNav(app, get(Extras.NAV) ?: ""))
        Cmd.SCROLL -> scrollFor(service, app, get, endBy)
        Cmd.WAIT -> waitFor(service, app, get)
        Cmd.SCREENSHOT -> screenshot(service, app, get)
        else -> fail("unknown command: $action")
    }

    private fun screenshot(service: MimicService, app: String, get: (String) -> String?): Result {
        val format = get(Extras.FORMAT) ?: Defaults.SCREENSHOT_FORMAT
        val quality = get(Extras.QUALITY)?.toIntOrNull() ?: Defaults.SCREENSHOT_QUALITY
        val scale = get(Extras.SCALE)?.toDoubleOrNull() ?: 1.0
        val bytes = service.captureScreenshot(app, format, quality, scale)
            ?: return fail("screenshot failed (unsupported, rate-limited, or capture denied)")
        return ok(bytes)
    }

    private fun view(service: MimicService, app: String, action: String, get: (String) -> String?): Result {
        val root = measured(Stage.ACTIVE_ROOT) { service.activeRoot(app) }
        var cfg = ViewConfig.from(get)
        // FIND defaults to a flat match list unless an explicit format is given.
        if (action == Cmd.FIND && get(Extras.FORMAT) == null) cfg = cfg.copy(format = "flat")
        return ok(NodeTree.render(root, cfg))
    }

    // poll the active window until a node matches the query, or the timeout. on
    // success returns the matches (like find); on timeout, a clear failure. it ends with a
    // refusal as soon as another app is in front: the client may not read that one.
    private fun waitFor(service: MimicService, app: String, get: (String) -> String?): Result {
        val query = get(Extras.QUERY)
        if (query.isNullOrEmpty()) return fail("wait needs a query (text/id/class/desc)")
        var cfg = ViewConfig.from(get)
        if (get(Extras.FORMAT) == null) cfg = cfg.copy(format = "flat")
        val timeoutMs = waitTimeoutMs(get)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val root = measured(Stage.ACTIVE_ROOT) { service.activeRoot(app) }
            NodeTree.renderMatches(root, cfg)?.let { return ok(it) }
            if (System.currentTimeMillis() >= deadline)
                return fail("wait: \"$query\" not found within ${"%.1f".format(timeoutMs / 1000.0)}s")
            Thread.sleep(Defaults.WAIT_POLL_MS)
        }
    }

    private fun waitTimeoutMs(get: (String) -> String?): Long =
        ((get(Extras.TIMEOUT)?.toDoubleOrNull() ?: Defaults.WAIT_TIMEOUT_S) * 1000).toLong()
            .coerceIn(0L, Defaults.WAIT_MAX_MS)

    private val SCROLL_DIRS = setOf("up", "down", "left", "right")

    // a text-only compact render of the screen, used as a cheap fingerprint to
    // detect that a scroll no longer moves content (the end has been reached).
    private val SIGNATURE_CFG = ViewConfig(
        format = "compact", filter = "text", maxDepth = Defaults.MAX_DEPTH, pkg = null,
        fields = null, by = null, query = null, match = Defaults.MATCH,
    )

    // scroll the active window in a direction. with a query, keep scrolling until a
    // node matches (returning the matches like find/wait), stopping at the timeout,
    // a scroll cap, or when a scroll no longer changes the screen (end of content).
    // without a query, perform `steps` scrolls (default 1) and report performed. either way
    // no scroll begins that might not have ended by endBy.
    private fun scrollFor(service: MimicService, app: String, get: (String) -> String?, endBy: Long): Result {
        val dir = (get(Extras.DIRECTION) ?: "").trim().lowercase()
        if (dir !in SCROLL_DIRS) return fail("scroll needs a direction: up | down | left | right")
        val query = get(Extras.QUERY)
        if (query.isNullOrEmpty()) return scrollSteps(service, app, dir, get, endBy)

        // the stop condition is an *on-screen* match. the accessibility tree can
        // include off-screen rows (e.g. a settings list), so match only visible
        // nodes -- otherwise scroll would "find" a node still below the fold that
        // the user can neither see nor tap. visibility narrows the caller's filter.
        var cfg = ViewConfig.from(get).plusFilter("visible")
        if (get(Extras.FORMAT) == null) cfg = cfg.copy(format = "flat")
        val maxSteps = stepCount(get, Defaults.SCROLL_MAX_STEPS)
        val deadline = System.currentTimeMillis() + waitTimeoutMs(get)
        // by default a match already on screen satisfies the scroll (scroll-into-
        // view). with skip_visible, ignore the starting matches and keep scrolling
        // until the query reappears in content that was not already shown -- "skip
        // what is here, find the next one in this direction".
        val skipVisible = get(Extras.SKIP_VISIBLE).let { it == "true" || it == "1" }
        var armed = !skipVisible
        var steps = 0
        val outOfTime = {
            fail(
                "scroll $dir: \"$query\" not found after $steps scroll(s), and no time is left for more; run it again, or use http",
                late = steps == 0,
            )
        }
        while (true) {
            val root = measured(Stage.ACTIVE_ROOT) { service.activeRoot(app) }
            if (armed) {
                NodeTree.renderMatches(root, cfg)?.let { return ok(it) }
            } else if (NodeTree.firstMatch(root, cfg) == null) {
                armed = true  // the starting matches have scrolled away
            }
            // over intents the timeout is cut to the time left, so it may be up only because of that.
            if (steps == 0 && !MimicService.scrollFits(endBy)) return outOfTime()
            if (steps >= maxSteps || System.currentTimeMillis() >= deadline)
                return fail("scroll $dir: \"$query\" not found after $steps scroll(s)")
            val before = signature(root)
            val scrolled = try {
                service.scroll(app, dir, Defaults.SCROLL_DURATION_MS, endBy)
            } catch (_: MimicService.OutOfTime) {
                return outOfTime()
            }
            if (!scrolled) return fail("scroll failed (no scrollable view?)")
            steps++
            // wait for the tree to reflect the drag; if it never changes within the
            // window, the content did not move -- the end was reached. polling (vs a
            // fixed delay) tolerates a tree that updates slowly under load.
            // a window cut short by endBy tells nothing about the end.
            val windowMs = minOf(Defaults.SCROLL_CHANGE_WINDOW_MS, endBy - SystemClock.uptimeMillis())
            if (windowMs <= 0) return outOfTime()
            if (!awaitChange(service, app, before, windowMs))
                return if (windowMs < Defaults.SCROLL_CHANGE_WINDOW_MS) outOfTime()
                else fail("scroll $dir: \"$query\" not found; reached the end of the content")
        }
    }

    // a text-only compact render of the screen -- a cheap fingerprint of what is on
    // screen, which shifts as content scrolls and holds steady at the end.
    private fun signature(root: AccessibilityNodeInfo): String =
        measured(Stage.SIGNATURE) { NodeTree.render(root, SIGNATURE_CFG).toString() }

    // poll until the screen differs from `before` (the drag moved content), or the
    // window elapses with no change (the content did not move -- the end).
    private fun awaitChange(service: MimicService, app: String, before: String, windowMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + windowMs
        while (true) {
            Thread.sleep(Defaults.WAIT_POLL_MS)
            if (signature(measured(Stage.ACTIVE_ROOT) { service.activeRoot(app) }) != before) return true
            if (System.currentTimeMillis() >= deadline) return false
        }
    }

    // if there is no time for all of them, it fails, and says how many were done.
    private fun scrollSteps(
        service: MimicService, app: String, dir: String, get: (String) -> String?, endBy: Long,
    ): Result {
        val steps = stepCount(get, 1)
        for (i in 0 until steps) {
            val scrolled = try {
                service.scroll(app, dir, Defaults.SCROLL_DURATION_MS, endBy)
            } catch (_: MimicService.OutOfTime) {
                return fail(
                    "scroll $dir: scrolled $i of $steps times, and no time is left for more; run it again for the rest, or use http",
                    late = i == 0,
                )
            }
            if (!scrolled) return fail("scroll failed (no scrollable view?)")
            if (i < steps - 1) Thread.sleep(Defaults.SCROLL_SETTLE_MS)
        }
        return ok(JSONObject().put("performed", true).put("scrolled", steps))
    }

    private fun stepCount(get: (String) -> String?, default: Int): Int =
        get(Extras.STEPS)?.toIntOrNull()?.coerceIn(1, Defaults.SCROLL_MAX_STEPS) ?: default

    // poll until the given package owns the active window, or the timeout.
    private fun waitForeground(pkg: String, timeoutMs: Long): Boolean {
        val service = MimicService.instance ?: return false
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (service.foregroundPackage() == pkg) return true
            Thread.sleep(Defaults.WAIT_POLL_MS)
        }
        return service.foregroundPackage() == pkg
    }

    private fun click(service: MimicService, app: String, get: (String) -> String?, endBy: Long): Result {
        val by = get(Extras.BY) ?: "coords"
        if (by == "coords")
            return performed(service.tap(app, int(get, Extras.X), int(get, Extras.Y), dur(get, Defaults.TAP_DURATION_MS), endBy))
        val node = resolve(service, app, get) ?: return fail("no node matched query")
        return performed(service.clickNode(app, node, endBy))
    }

    // with a by/query, target the matching node; without one, target whatever node
    // currently holds input focus.
    private fun setText(service: MimicService, app: String, get: (String) -> String?): Result {
        val text = get(Extras.TEXT) ?: return fail("missing text")
        val node = if (get(Extras.QUERY).isNullOrEmpty()) {
            service.focusedInput(app) ?: return fail("no focused input; pass --id/--text to target a field")
        } else {
            resolve(service, app, get) ?: return fail("no node matched query")
        }
        return performed(service.setNodeText(app, node, text))
    }

    // locate the first node matching the by/query/match args in the active
    // window, fresh at call time (stateless interaction).
    private fun resolve(service: MimicService, app: String, get: (String) -> String?): AccessibilityNodeInfo? =
        if (get(Extras.QUERY).isNullOrEmpty()) null
        else NodeTree.firstMatch(measured(Stage.ACTIVE_ROOT) { service.activeRoot(app) }, ViewConfig.from(get))

    // list launchable apps (package, label, launcher component), optionally
    // filtered by a substring of either. only apps visible through the manifest
    // <queries> (launcher activities) are returned, so no broad-visibility
    // permission is needed; the component is ready to pass to launch.
    private fun packages(ctx: Context, get: (String) -> String?): Result {
        val query = get(Extras.QUERY)?.trim()?.lowercase()?.ifEmpty { null }
        val fuzzy = get(Extras.FUZZY).let { it == "true" || it == "1" }
        val pm = ctx.packageManager
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val all = pm.queryIntentActivities(main, 0).mapNotNull { ri ->
            val ai = ri.activityInfo ?: return@mapNotNull null
            Triple(ri.loadLabel(pm).toString(), ai.packageName, "${ai.packageName}/${ai.name}")
        }
        val rows = when {
            query == null -> all.sortedBy { it.first.lowercase() }
            // approximate: rank by min edit distance to label words / package, keep
            // close matches so a typo ("settngs") still finds "settings".
            fuzzy -> all.map { it to score(query, it.first, it.second) }
                .filter { it.second <= maxOf(2, query.length / 2) }
                .sortedBy { it.second }
                .map { it.first }
            else -> all.filter { query in it.first.lowercase() || query in it.second.lowercase() }
                .sortedBy { it.first.lowercase() }
        }
        val arr = JSONArray()
        for ((label, pkg, component) in rows) {
            arr.put(JSONObject().put("package", pkg).put("label", label).put("component", component))
        }
        return ok(arr)
    }

    // distance of a query to an app: 0 if it is a substring of the label/package,
    // else the smallest edit distance to any label word or the package's last segment.
    private fun score(q: String, label: String, pkg: String): Int {
        val l = label.lowercase()
        val p = pkg.lowercase()
        if (q in l || q in p) return 0
        val candidates = l.split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() } + p.substringAfterLast('.')
        return candidates.minOfOrNull { editDistance(q, it) } ?: editDistance(q, l)
    }

    private fun editDistance(a: String, b: String): Int {
        val prev = IntArray(b.length + 1) { it }
        val cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
            }
            System.arraycopy(cur, 0, prev, 0, cur.size)
        }
        return prev[b.length]
    }

    // what a launch will start, and the package to authorize it as. the intent can only
    // start an activity of that package. without an intent there is nothing to start, and
    // problem says why; that is reported only once authorized, since it can tell which
    // apps are installed. shown describes the resolved intent, including launcher entries.
    private class Launch(val target: String, val intent: Intent?, val problem: String? = null, val shown: String? = null)

    // work out a launch from its arguments: a package (its launcher), an explicit
    // component, or an action/uri, within the package if one is given. throws on
    // arguments that make no sense, a component outside the given package among them, and on
    // an intent too long for the prompt.
    private fun resolveLaunch(ctx: Context, get: (String) -> String?): Launch {
        val arg = { k: String -> get(k)?.ifEmpty { null } }
        val pkg = arg(Extras.PACKAGE)
        val component = arg(Extras.COMPONENT)?.let {
            ComponentName.unflattenFromString(it) ?: throw IllegalArgumentException("bad component: $it")
        }
        val action = arg(Extras.ACTION)
        val uri = arg(Extras.URI)
        // as a target, "*" would mean every app.
        if (pkg == Permissions.TARGET_ANY || component?.packageName == Permissions.TARGET_ANY)
            throw IllegalArgumentException("bad package: ${Permissions.TARGET_ANY}")
        if (pkg != null && component != null && pkg != component.packageName)
            throw IllegalArgumentException("package $pkg does not match component ${component.flattenToShortString()}")
        return when {
            component != null -> {
                if (component in launcherEntries(ctx, component.packageName))
                    asked(ctx, component.packageName, launcherEntry(component))
                else asked(ctx, component.packageName, Intent().setComponent(component))
            }
            action != null || uri != null -> {
                val intent = Intent(action ?: Intent.ACTION_VIEW)
                uri?.let { intent.data = Uri.parse(it) }
                if (pkg != null) asked(ctx, pkg, intent.setPackage(pkg)) else resolveImplicit(ctx, intent)
            }
            // not getLaunchIntentForPackage: that prefers an activity of CATEGORY_INFO, which
            // is not what the user would tap.
            pkg != null -> launcherEntries(ctx, pkg).firstOrNull()?.let { asked(ctx, pkg, launcherEntry(it)) }
                ?: Launch(pkg, null, "no launch intent for package: $pkg")
            else -> throw IllegalArgumentException("launch needs one of: package, component, action, uri")
        }
    }

    // pin an intent that names no app to the activity android would start for it now. if
    // several apps match and none is the default, android gives its own chooser, which is
    // not among the matches: what would start is then unknown, so nothing is.
    private fun resolveImplicit(ctx: Context, intent: Intent): Launch {
        val pm = ctx.packageManager
        val found = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
            ?.let { ComponentName(it.packageName, it.name) }
        val matches = pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            .map { ComponentName(it.activityInfo.packageName, it.activityInfo.name) }
        if (found == null || found !in matches)
            return Launch("(intent)", null, "no single app to launch for this; name one with package", describe(intent))
        return asked(ctx, found.packageName, intent.setComponent(found))
    }

    // a blocked app is refused before its intent is described: that can fail too, and the
    // client would hear of it instead, which tells the two apart.
    private fun asked(ctx: Context, target: String, intent: Intent): Launch {
        if (Blocklist.blocks(ctx, target)) throw Blocklist.Refused(Blocklist.ERROR).apply { about = target }
        return Launch(target, intent, shown = describe(intent))
    }

    private fun launcherEntry(component: ComponentName): Intent =
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(component)

    // the activities that the app offers to launchers, as PACKAGES lists them, android's
    // preferred one first.
    private fun launcherEntries(ctx: Context, pkg: String): List<ComponentName> {
        val offered = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg)
        return ctx.packageManager.queryIntentActivities(offered, 0)
            .map { ComponentName(it.activityInfo.packageName, it.activityInfo.name) }
    }

    // everything an intent made here can have in it, a line each. what could make the prompt
    // read differently from what it says (line breaks, characters that are invisible or turn
    // the text around) is written out. never cut short: the user must see what they allow.
    private fun describe(intent: Intent): String {
        val text = listOf(
            "action" to intent.action,
            "uri" to intent.dataString,
            "package" to intent.`package`,
            "component" to intent.component?.flattenToString(),
        ).mapNotNull { (name, value) -> value?.let { "$name: ${plain(it)}" } }.joinToString("\n")
        require(text.length <= Defaults.INTENT_SHOWN_MAX) { "too long to show the user for approval" }
        return text
    }

    private fun plain(text: String): String = buildString {
        for (c in text) if (c == ' ' || !(c.isWhitespace() || c.isISOControl() || c.category in HIDDEN)) append(c)
        else append("\\u%04x".format(c.code))
    }

    private val HIDDEN = setOf(
        CharCategory.FORMAT, CharCategory.UNASSIGNED, CharCategory.PRIVATE_USE, CharCategory.SURROGATE,
    )

    // start what was resolved. uses the mimic service context when available, and does
    // not need it otherwise. note: android background-activity-launch rules may block
    // this unless the app is foreground-recent; the screen must be unlocked.
    private fun start(ctx: Context, launch: Launch, get: (String) -> String?): Result {
        // before the problem too: that would tell whether a blocked app is installed.
        if (Blocklist.blocks(ctx, launch.target)) return fail(Blocklist.ERROR)
        val intent = launch.intent ?: return fail(launch.problem ?: "nothing to launch")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            Sessions.checkExecution()
            (MimicService.instance ?: ctx).startActivity(intent)
            val launched = JSONObject().put("launched", true)
            // --wait: block until the launched app owns the active window.
            val wantWait = get(Extras.WAIT).let { it == "true" || it == "1" }
            if (wantWait) launched.put("foreground", waitForeground(launch.target, waitTimeoutMs(get)))
            ok(launched)
        } catch (e: Exception) {
            // android's message can name the app, which may have been blocked just now.
            if (Blocklist.blocks(ctx, launch.target)) fail(Blocklist.ERROR) else fail("launch failed: ${e.message}")
        }
    }

    private fun performed(done: Boolean): Result =
        if (done) ok(JSONObject().put("performed", true)) else fail("action failed")

    private fun int(get: (String) -> String?, key: String): Int =
        get(key)?.trim()?.toIntOrNull() ?: throw IllegalArgumentException("missing or invalid integer argument: $key")

    private fun dur(get: (String) -> String?, default: Long): Long =
        get(Extras.DURATION)?.toLongOrNull() ?: default
}
