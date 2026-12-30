package com.khimaros.mimic

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

// debug builds only: lets the e2e suite put the app into states no client can reach
// on cue. it changes surfaces and revokes clients while a prompt covers the ui, stops
// requests at the authorization boundary, breaks a pref or all of storage, and kills the
// process. it holds no logic of its own: what is tested is always the shipped code.
// answers like CommandReceiver does, and like it works off the main thread, where
// android allows network use and the app allows changes that are saved (see Storage).
class TestHooks : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val ctx = context.applicationContext
        val get = { k: String -> intent.getStringExtra(k) ?: "" }
        val pending = goAsync()
        Thread {
            val result = try {
                Storage.load(ctx)  // some hooks use it with the lock held
                Commands.Result(true, run(ctx, get), null)
            } catch (e: Exception) {
                Commands.Result(false, null, e.toString())
            }
            // SIGKILL, the moment the operation reports success: what it has not written
            // by now is lost. there is no answer then, so an answer means it failed.
            if (result.ok && get("die") == "true") Process.killProcess(Process.myPid())
            pending.setResultData(Base64.encodeToString(result.toJson().toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
            pending.finish()
        }.start()
    }

    // Exercise the overlay's accessibility actions without suspending the service
    // with uiautomator. Only the session buttons are eligible, never approvals.
    private fun sessionButton(title: String, inspect: Boolean): JSONObject {
        check(title in setOf("Session", "Pause", "Resume", "Stop", "More", "Turn off", "Back"))
        val task = FutureTask(Callable {
            if (android.os.Build.VERSION.SDK_INT < 29) throw IllegalStateException("Session button inspection requires API 29")
            val views = ArrayList<android.view.View>()
            for (root in android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                root.findViewsWithText(views, title, if (title == "Session")
                    android.view.View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION else android.view.View.FIND_VIEWS_WITH_TEXT)
            }
            val button = views.filterIsInstance<android.widget.Button>().singleOrNull {
                it.context is MimicService && it.isShown && (if (title == "Session")
                    it.contentDescription?.startsWith("Session controls · ") == true else it.text.toString() == title)
            }
            val response = JSONObject().put("found", button != null)
            if (button != null) {
                // The expanded controls scroll, so a button can be clipped at large font sizes.
                val rect = android.graphics.Rect()
                button.getDrawingRect(rect)
                button.requestRectangleOnScreen(rect, true)
                if (!button.getGlobalVisibleRect(rect)) return@Callable JSONObject().put("found", false)
                val location = IntArray(2)
                button.getLocationOnScreen(location)
                response.put("button_x", location[0] + button.width / 2)
                response.put("button_y", location[1] + button.height / 2)
                response.put("width", button.rootView.width)
                button.rootView.getLocationOnScreen(location)
                response.put("bottom", location[1] + button.rootView.height)
                val labels = ArrayList<android.view.View>()
                button.rootView.findViewsWithText(labels, " · ", android.view.View.FIND_VIEWS_WITH_TEXT)
                val status = labels.filterIsInstance<android.widget.TextView>().singleOrNull {
                    it !is android.widget.Button && it.isShown
                }
                response.put("status", status?.text?.toString().orEmpty())
                // Where a test can really touch the overlay without pressing any control.
                if (status != null) {
                    val xy = IntArray(2)
                    status.getLocationOnScreen(xy)
                    response.put("status_bounds",
                        "[${xy[0]},${xy[1]}][${xy[0] + status.width},${xy[1] + status.height}]")
                }
                response.put("description", button.contentDescription.toString())
                response.put("front", MimicService.instance?.foregroundPackage())
                response.put("clicked", !inspect && button.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            }
            response
        })
        Handler(Looper.getMainLooper()).post(task)
        return task.get(3, TimeUnit.SECONDS)
    }

    // What the Activity tab shows, and where. uiautomator can unbind the service, which ends
    // the session that is shown. Only looks (and scrolls): a test taps through adb input.
    private fun activityView(name: String): JSONObject {
        val id = mapOf("tab_audit" to R.id.tab_audit, "session_receipt" to R.id.session_receipt,
            "details" to R.id.details, "audit_list" to R.id.audit_list).getValue(name)
        val task = FutureTask(Callable {
            if (android.os.Build.VERSION.SDK_INT < 29) throw IllegalStateException("Activity inspection requires API 29")
            val view = android.view.inspector.WindowInspector.getGlobalWindowViews()
                .filter { it.windowVisibility == android.view.View.VISIBLE }
                .mapNotNull { it.findViewById<android.widget.TextView>(id) }
                .singleOrNull { it.isShown && it.isLaidOut }
                ?: return@Callable JSONObject().put("found", false)
            view.requestRectangleOnScreen(android.graphics.Rect(0, 0, view.width, view.height), true)
            val xy = IntArray(2)
            view.getLocationOnScreen(xy)
            JSONObject().put("found", true).put("text", view.text.toString())
                .put("bounds", "[${xy[0]},${xy[1]}][${xy[0] + view.width},${xy[1] + view.height}]")
        })
        Handler(Looper.getMainLooper()).post(task)
        return task.get(3, TimeUnit.SECONDS)
    }

    private fun run(ctx: Context, get: (String) -> String): JSONObject = when (val op = get("op")) {
        "surface" -> {
            set(ctx, get("surface"), get("value") == "true")
            JSONObject()
        }
        "rules" -> Permissions.rules(ctx, get("id")).let { rules ->
            JSONObject().put("rules", JSONArray(rules.map { "${it.allow} ${it.cls} ${it.target}" }))
                .put("ids", JSONArray(rules.map { it.id }))
        }
        "grant" -> {
            answer(ctx, get("id"), get("class"), get("target"), get("allow") == "true")
            JSONObject()
        }
        "revoke_grants" -> {
            revokeGrants(ctx, get("id"))
            JSONObject()
        }
        "revoke_grant" -> JSONObject().put("found", Permissions.revoke(ctx, get("id"), get("rule")))
        "colliding_ids" -> collidingIds(ctx, get("id"))
        "colliding_clients" -> collidingClients(ctx, get("id"))
        "colliding_recovery" -> collidingRecovery(ctx, get("id"))
        "clients" -> JSONObject().put("ids", JSONArray(TokenStore.list(ctx).map { it.id }))
        // android gives it only to the app in front, so an empty answer may just mean that.
        "clipboard" -> JSONObject().put("text", ctx.getSystemService(ClipboardManager::class.java)
            .primaryClip?.getItemAt(0)?.text?.toString() ?: "")
        "cancelled_mint" -> cancelledMint(ctx, get("by"), step(get("during")))
        "unsaved_revocation" -> unsavedRevocation(ctx, get("change"), get("id"), get("other"), step(get("fails")))
        "offered" -> offered(ctx, get("change"), get("id"), get("target"), step(get("fails")))
        "overruled" ->
            overruled(ctx, get("id"), get("target"), get("denied"), get("again") == "true", checkNotNull(step(get("during"))))
        "denied_meanwhile" ->
            deniedMeanwhile(ctx, get("id"), get("target"), checkNotNull(step(get("during"))), get("breaks") == "true")
        "denied_at_rename" -> deniedAtRename(ctx, get("id"), get("target"), get("breaks") == "true")
        "race_retry" -> raceRetry(ctx, get("id"))
        "block_save" -> {
            blockSave(ctx, get("id"))
            JSONObject()
        }
        "release_save" -> JSONObject().put("blocked", releaseSave())
        "retry" -> {
            val fails = step(get("fails"))
            Storage.retry(if (fails == null) ctx else FaultyStorage(ctx, { step, _ -> step == fails }))
            JSONObject()
        }
        "input_windows" -> {
            val result = JSONArray()
            for (window in checkNotNull(MimicService.instance).windows) {
                val rect = android.graphics.Rect().also { window.getBoundsInScreen(it) }
                result.put(JSONObject().put("type", window.type).put("rootless", window.root == null)
                    .put("bounds", JSONArray(listOf(rect.left, rect.top, rect.right, rect.bottom))))
            }
            JSONObject().put("windows", result)
        }
        "screen_ready" -> {
            val service = MimicService.instance
            val ready = try {
                service?.requireAllowed(get("target"))
                service != null
            } catch (e: Blocklist.Refused) {
                if (e.message != Blocklist.UNKNOWN_ERROR && e.message != Blocklist.FRONT_ERROR) throw e
                false
            }
            JSONObject().put("ready", ready)
        }
        "activity_view" -> activityView(get("name"))
        "session_button" -> sessionButton(get("title"), get("inspect") == "true")
        "set_mode" -> JSONObject().put("found", TokenStore.setMode(ctx, get("id"), get("mode")))
        "mode" -> JSONObject().put("mode", TokenStore.list(ctx).first { it.id == get("id") }.mode)
        "mint" -> JSONObject().put("id", mint(ctx, "minted").id)
        "unsaved" -> JSONObject().put("unsaved", Storage.problem() != null).put("failures", Storage.failures().size)
        "storage" -> JSONObject().put("problem", Storage.problem()?.name ?: "")
            .put("file", stateFile(ctx).exists())
            .put("old", OLD.any { oldFile(ctx, it).exists() || oldBackup(ctx, it).exists() })
        "break_storage" -> {
            breakStorage(ctx, get("value") == "true")
            JSONObject()
        }
        "old_format" -> {
            oldFormat(ctx, get("how"), get("beside") == "true")
            JSONObject()
        }
        "clear" -> {
            val fails = step(get("fails"))
            TokenStore.clear(FaultyStorage(ctx, { step, _ -> step == fails }))
            JSONObject()
        }
        "damage" -> {
            damage(ctx, get("how"))
            JSONObject()
        }
        "leave_plain" -> {
            leavePlain(ctx, get("days").toLong(), get("again") == "true")
            JSONObject()
        }
        "keep_file" -> {
            stateFile(ctx).copyTo(kept(ctx), overwrite = true)
            JSONObject()
        }
        "put_file_back" -> {
            keepGood(ctx)
            kept(ctx).copyTo(stateFile(ctx), overwrite = true)
            JSONObject()
        }
        "lose_anchor" -> {
            keepGood(ctx)
            check(anchorFile(ctx).delete()) { "there was no anchor" }
            JSONObject()
        }
        "lose_file" -> {
            keepGood(ctx)
            check(stateFile(ctx).delete()) { "there was no file" }
            JSONObject()
        }
        "interrupted" -> {
            interrupted(ctx, checkNotNull(step(get("before"))))
            JSONObject()
        }
        // not while a save is changing it.
        "anchor" -> synchronized(checkNotNull(static(Storage::class.java, "saving"))) {
            JSONObject().put("prints", JSONArray(Anchor(ctx.dataDir).read().orEmpty()))
        }
        "abandoned" -> abandoned(ctx, get("id"), get("target"), get("how"))
        "start_unsynced" -> startUnsynced(ctx, get("empty") == "true")
        "clock_seen" -> {
            clockSeen(ctx, get("ahead").toLongOrNull())
            JSONObject()
        }
        "die_in_save" -> dieInSave(ctx, get("change"), get("id"), checkNotNull(step(get("before"))))
        "late_renewal" -> lateRenewal(ctx, get("id"))
        "blocked_for" -> blockedFor(ctx, get("hours").toLong(), get("back").toLong())
        "trust_clock" -> {
            val fails = step(get("fails"))
            JSONObject().put("trusted", TokenStore.trustClock(FaultyStorage(ctx, { step, _ -> step == fails })))
        }
        "clock_behind" -> JSONObject().put("behind", WallClock.behind(System.currentTimeMillis()))
        "valid_earlier" -> validEarlier(ctx, get("id"), get("ms").toLong())
        "stale_renewal" -> staleRenewal(ctx, get("id"), get("how"))
        "coverage" -> onClockWriter {
            val file = if (get("fail") == "true") object : StateFile(ctx.dataDir, WallClock.NAME) {
                override fun prepare(content: ByteArray) { throw java.io.IOException("checkpoint failure") }
            } else StateFile(ctx.dataDir, WallClock.NAME)
            synchronized(checkNotNull(static(WallClock::class.java, "lock"))) {
                WallClock::class.java.getDeclaredField("file").apply { isAccessible = true }.set(null, file)
                WallClock::class.java.getDeclaredField("coveredUntil").apply { isAccessible = true }.setLong(null, 0)
            }
            JSONObject()
        }
        "short_restarts" -> {
            // Replay consecutive twenty-minute process lifetimes against a frozen wall.
            val boot = static(WallClock::class.java, "boot") as Int
            val start = System.currentTimeMillis()
            var wall = start
            var elapsed = 0L
            repeat(75) {
                val disk = WallClock.encode(wall, elapsed)
                elapsed += HOUR_MS / 3
                wall = WallClock.decode(disk, boot, elapsed)
            }
            val disk = WallClock.encode(wall, elapsed)
            val legacy = "clock seen 1\n$start\n".toByteArray()
            JSONObject().put("advanced", wall - start)
                .put("legacy", WallClock.decode(legacy, boot, elapsed) - start)
                .put("reboot", WallClock.decode(disk, boot + 1, 0L) - wall)
                .put("late_boot", WallClock.decode(disk, boot + 1, 12 * HOUR_MS) - wall)
                .put("regression", runCatching { WallClock.decode(disk, boot, elapsed - 1) }.isFailure)
        }
        "pair_recovery" -> {
            val code = startPairing(ctx, System.currentTimeMillis())
            seen(System.currentTimeMillis() + 2 * DAY_MS)
            check(TokenStore.trustClock(ctx))
            val now = System.currentTimeMillis()
            val permit = checkNotNull(Access.Arrival().permit(ctx, Surface.HTTP))
            JSONObject().put("window", TokenStore.pairingActive(now))
                .put("paired", TokenStore.redeem(permit, ctx, code, now, "old-era") != null)
        }
        "pair_while_behind" -> pairWhileBehind(ctx)
        "delivery" -> delivery(ctx, get("id"), get("how"), get("command"))
        "file" -> JSONObject().put("text", stateFile(ctx).readText())
        "expire" -> {
            expire(ctx, get("id"), get("ms").toLong())
            JSONObject()
        }
        "expires" -> JSONObject().put("expires", TokenStore.list(ctx).first { it.id == get("id") }.expires)
        "renew" -> {
            val fails = step(get("fails"))
            JSONObject().put("found", TokenStore.renew(FaultyStorage(ctx, { step, _ -> step == fails }), get("id")))
        }
        "copy_secret" -> copySecret(ctx, get("ms").toLong(), get("then"), get("foreign"), get("replayed") == "true")
        "repair" -> {
            repair(ctx)
            JSONObject()
        }
        "break_approval" -> {
            breakApproval(ctx, get("value") == "true")
            JSONObject()
        }
        "hold" -> {
            hold()
            JSONObject()
        }
        "release" -> {
            release(ctx, get("surface"), get("client"))
            JSONObject()
        }
        "revoke" -> JSONObject().put("found", TokenStore.revoke(ctx, get("id")))
        "late_pair" -> latePair(ctx, get("revoke"), get("code"))
        "late_run" -> lateRun(ctx, get("id"), get("revoke") == "true", get("package"))
        "late_answer" -> lateAnswer(ctx, get("revoke"), get("at"), get("code"))
        "race_pair" -> racePair(ctx, get("during"))
        "locked_changes" -> lockedChanges(ctx)
        "block" -> {
            Blocklist.beginAdd(ctx, get("package"))()
            JSONObject()
        }
        "unblock" -> {
            val fails = step(get("fails"))
            Blocklist.beginRemove(FaultyStorage(ctx, { step, _ -> step == fails }), get("package"))()
            JSONObject()
        }
        "blocked" -> JSONObject().put("blocked", Blocklist.blocks(ctx, get("package")))
        "late_block" -> late(ctx, get("command"), get("id")) { Blocklist.beginAdd(ctx, get("package"))() }
        "late_front" -> late(ctx, get("command"), get("id")) { goHome() }
        "gesture_meets_prompt" -> gestureMeetsPrompt()
        "gesture_meets_home" -> gestureMeetsHome()
        "gesture_runs_on" -> gestureRunsOn(get("ms").toLong(), get("interrupt") == "true")
        "gesture_unreported" -> gestureUnreported()
        "scroll_not_lifted" -> scrollNotLifted()
        "gesture_in_time" -> gestureInTime(ctx, get("command"), get("left").toLong())
        "redacted" -> redacted(get("type").toInt(), get("password") == "true", get("editable") == "true")
        "audit" -> AuditLog.view(ctx, AUDIT_SHOWN).let { json(it) }
        // fails: it has to report that it was not cleared completely.
        "clear_audit" -> {
            val failed = try {
                AuditLog.clear(ctx)
                false
            } catch (e: IOException) {
                if (get("fails") != "true") throw e
                true
            }
            check(failed == (get("fails") == "true")) { "cleared completely" }
            JSONObject()
        }
        "clear_during_start" -> clearDuringStart(ctx)
        "turn_over_audit" -> turnOverAudit()
        "audit_kept_until_known" -> auditKeptUntilKnown(ctx)
        "follow_ups" -> followUps(ctx, get("id"))
        "break_audit" -> {
            for (file in auditFiles(ctx) + auditDir(ctx))
                check(file.setWritable(get("value") != "true")) { "could not change ${file.name}" }
            JSONObject()
        }
        "damage_audit" -> {
            damageAudit(ctx, get("how"))
            JSONObject()
        }
        "audit_rotation" -> auditRotation(ctx)
        "audit_undeletable" -> auditUndeletable(ctx)
        "audit_ceiling" -> auditCeiling(ctx, get("how"))
        "audit_told" -> auditTold(ctx, get("how"))
        "audit_bounds" -> auditBounds(ctx, get("how"))
        "audit_counted" -> auditCounted(ctx)
        "audit_exports" -> auditExports(ctx)
        "late_approval" -> lateApproval(ctx, get, get("left").toLongOrNull())
        "failed_lookup" -> failedLookup(ctx, get("id"), get("then"))
        "damage_switches" -> {
            damageSwitches(ctx, get("how"))
            if (get("locked") == "true") lockSwitches(ctx, true)
            JSONObject()
        }
        "unlock_switches" -> {
            lockSwitches(ctx, false)
            JSONObject()
        }
        "switches_damaged" -> JSONObject().put("damaged", switchesDamaged(ctx))
        "stall_audit" -> {
            stall(AuditLog::class.java, "writer", get("ms").toLong())
            JSONObject()
        }
        "stall_watchdog" -> {
            stall(HostService::class.java, "watchdog", get("ms").toLong())
            JSONObject()
        }
        "die_before_audit" -> dieBeforeAudit(ctx, get("id"))
        "die_in_clear" -> dieInClear(ctx)
        "audit_damage_at_rotation" -> auditDamageAtRotation(ctx, get("how"))
        "switch" -> {
            switch(ctx, get("name"), get("value"))
            // what android writes in the background is on disk after this, with nothing changed.
            check(ctx.getSharedPreferences(SWITCHES, Context.MODE_PRIVATE).edit().commit()) { "not on disk" }
            JSONObject()
        }
        "journals" -> journals(ctx)
        "bind" -> {
            AppState.setBindAddress(ctx, get("address"))
            JSONObject()
        }
        else -> throw IllegalArgumentException("unknown op: $op")
    }

    private fun set(ctx: Context, surface: String, value: Boolean) = when (surface) {
        "intents" -> AppState.setIntents(ctx, value)
        "http" -> AppState.setHttp(ctx, value)
        "mcp" -> AppState.setMcp(ctx, value)
        else -> throw IllegalArgumentException("unknown surface: $surface")
    }

    // any switch that the audit log has to know of.
    private fun switch(ctx: Context, name: String, value: String) = when (name) {
        "approval" -> AppState.setRequireApproval(ctx, value == "true")
        "address" -> AppState.setBindAddress(ctx, value)
        "all" -> AppState.setAllSurfaces(ctx, value == "true")
        else -> set(ctx, name, value == "true")
    }

    private fun offAndOn(ctx: Context, surface: String) {
        set(ctx, surface, false)
        set(ctx, surface, true)
    }

    // give the approval pref (AppState's PREFS and KEY_APPROVAL) the wrong type, so
    // that reading it throws a ClassCastException, as SharedPreferences documents: an
    // error no handler expects. false removes it, which is back to the default, on.
    private fun breakApproval(ctx: Context, broken: Boolean) {
        val edit = ctx.getSharedPreferences(SWITCHES, Context.MODE_PRIVATE).edit()
        if (broken) edit.putString("require_approval", "broken") else edit.remove("require_approval")
        edit.apply()
    }

    private fun auditDir(ctx: Context) = File(ctx.filesDir, "audit")

    private fun auditFiles(ctx: Context): List<File> =
        auditDir(ctx).listFiles().orEmpty().filter { it.name.endsWith(".log") }.sortedBy { it.name }

    private fun json(view: AuditChain.View) = JSONObject().put("lines", JSONArray(view.lines))
        .put("dropped", view.dropped).put("last", view.last).put("hash", view.hash).put("problem", view.problem ?: "")
        .put("undeleted", view.undeleted).put("bounded", view.bounded)

    // change the newest file behind the app's back. unfinished: as after a crash in the middle of
    // a write, but the app has to be restarted to take it for that.
    private fun damageAudit(ctx: Context, how: String) {
        val file = auditFiles(ctx).last()
        val text = file.readText()
        file.writeText(when (how) {
            // the same length, so only the hashes tell.
            "changed" -> text.replaceFirst("\"k\":\"", "\"k\":\"X").let { it.removeRange(it.indexOf("\"k\":\"X") + 6, it.indexOf("\"k\":\"X") + 7) }
            "removed" -> text.lines().let { (it.take(1) + it.drop(2)).joinToString("\n") }
            // what is left is whole, so only that the app knew more tells.
            "shortened" -> text.trimEnd('\n').substringBeforeLast('\n') + "\n"
            "unfinished" -> text + "0123 {\"n\":"
            else -> throw IllegalArgumentException("unknown damage: $how")
        })
    }

    // a log of its own with small segments, to see what is left after many entries: "whole", and
    // the same once a segment in the middle, or the oldest one, is gone.
    private fun auditRotation(ctx: Context): JSONObject {
        val dir = File(ctx.cacheDir, "test-audit")
        smallLog(dir)
        val files = dir.listFiles().orEmpty().filter { it.name.endsWith(".log") }.sortedBy { it.name }
        val out = JSONObject().put("whole", json(AuditChain(dir, 1_000, 4).view(1))).put("files", files.size)
        for ((name, file) in listOf("middle" to files[1], "oldest" to files[0])) {
            val content = file.readBytes()
            file.delete()
            out.put(name, json(AuditChain(dir, 1_000, 4).view(1)))
            file.writeBytes(content)
            // the damage is remembered there, and would otherwise be found in the next one too.
            File(dir, AuditNotesFile.NAME).delete()
        }
        dir.deleteRecursively()
        return out
    }

    private val filler = AuditChain.Entry("test", 1, listOf("filler" to "x".repeat(100)))

    // a new log in dir, with so many entries that its first segments have been dropped.
    private fun smallLog(dir: File): AuditChain {
        dir.deleteRecursively()
        return AuditChain(dir, 1_000, 4).also { chain -> repeat(100) { chain.append(listOf(filler)) } }
    }

    // old segments that cannot be deleted: directories with something in them, by the names of
    // some that were dropped. "one": the log once there is one of them; "refused": whether it
    // stops growing with as many as are put up with; "full": the log then; "after": and once
    // they are gone, and something more was written.
    private fun auditUndeletable(ctx: Context): JSONObject {
        val dir = File(ctx.cacheDir, "test-audit")
        val chain = smallLog(dir)
        val stuck = (1..AuditChain.MAX_UNDELETED).map { File(dir, "%08d-%08d.log".format(Locale.ROOT, 1, it)) }
        for (file in stuck) check(!file.exists()) { "${file.name} was not dropped" }
        check(File(stuck.first(), "x").mkdirs())
        repeat(20) { chain.append(listOf(filler)) }
        val out = JSONObject().put("one", json(chain.view(40)))
        for (file in stuck.drop(1)) check(File(file, "x").mkdirs())
        val refused = try {
            repeat(20) { chain.append(listOf(filler)) }
            false
        } catch (_: IOException) {
            true
        }
        out.put("refused", refused).put("full", json(chain.view(1)))
        for (file in stuck) check(file.deleteRecursively())
        chain.append(listOf(filler))
        out.put("after", json(chain.view(1)))
        dir.deleteRecursively()
        return out
    }

    // a log of its own, none of whose files can be deleted. "few", "many": it has one segment, or
    // as many as are kept, and is cleared over and over. "damaged": as few, and then its newest file
    // is changed, and another process goes on with it. "rotation": it is written to instead.
    // "succeeded": how often that worked. "most": the most files there ever were. "room": there is
    // space left in the newest one. "appended", "cleared": whether that works then; "..._after": and
    // once files can be deleted again. "files": how many there are in the end.
    private fun auditCeiling(ctx: Context, how: String): JSONObject {
        val dir = File(ctx.cacheDir, "test-audit")
        dir.deleteRecursively()
        var deletes = true
        val open = { AuditChain(dir, 1_000, 4, delete = { deletes && it.delete() }) }
        var chain = open()
        val files = { dir.listFiles().orEmpty().filter { it.name.endsWith(".log") }.sortedBy { it.name } }
        val works = { change: () -> Unit -> try { change(); true } catch (_: IOException) { false } }
        val append = { works { chain.append(listOf(filler)) } }
        val clear = { works { chain.clear(emptyList()) } }
        repeat(if (how == "many") 100 else 1) { check(append()) { "could not write" } }
        deletes = false
        var succeeded = 0
        var most = 0
        repeat(if (how == "rotation") 200 else 10) {
            if (if (how == "rotation") append() else clear()) succeeded++
            most = maxOf(most, files().size)
        }
        val out = JSONObject().put("succeeded", succeeded).put("most", most).put("room", files().last().length() < 1_000)
        if (how == "damaged") {
            files().last().appendText("x\n")
            chain = open()
        }
        out.put("appended", append()).put("cleared", clear())
        deletes = true
        out.put("appended_after", append()).put("cleared_after", clear()).put("files", files().size)
            .put("problem", chain.view(0).problem ?: "")
        dir.deleteRecursively()
        return out
    }

    // a log of its own that has lost two commands and an event, and tells of that in an entry. then
    // its notes are as they were before, as if the app had died when the entry was synced and the
    // notes were not, and other processes go on with it. "crash": just that. "unwritable": the notes
    // could not be written, instead. "missed": the next process loses a command before it has looked
    // at the log. "rotation": that entry has been dropped since. "clear": the log was damaged, and
    // it was clearing it that told of all this. "torn": four bytes had been cut off as well, and the
    // entry about that was synced, but not all of the one about the loss: "torn" bytes of that are
    // left. "lines": the whole log in the end.
    private fun auditTold(ctx: Context, how: String): JSONObject {
        val dir = File(ctx.cacheDir, "test-audit")
        dir.deleteRecursively()
        val open = { AuditChain(dir, 1_000, 4) }
        val newest = { dir.listFiles().orEmpty().filter { it.name.endsWith(".log") }.maxByOrNull { it.name }!! }
        val notes = File(dir, AuditNotesFile.NAME)
        var chain = open()
        chain.append(listOf(filler))
        if (how == "torn") {
            newest().appendText("0123")
            chain = open()
            chain.view(0)
        }
        chain.missed(true, 5)
        chain.missed(true, 6)
        chain.missed(false, 7)
        if (how == "clear") {
            newest().appendText("x\n")
            check(chain.view(0).problem != null) { "the damage was not found" }
        }
        val before = notes.readBytes()
        if (how == "unwritable") check(notes.setWritable(false)) { "could not change the notes" }
        if (how == "clear") chain.clear(emptyList()) else chain.append(listOf(filler))
        if (how == "rotation") repeat(60) { chain.append(listOf(filler)) }
        val out = JSONObject()
        if (how == "torn") {
            val text = newest().readText()
            val cut = text.substring(0, text.indexOf("\"k\":\"gap\""))
            newest().writeText(cut)
            out.put("torn", cut.length - cut.lastIndexOf('\n') - 1)
        }
        if (how == "unwritable") check(notes.readBytes().contentEquals(before)) { "the notes were written" }
        else notes.writeBytes(before)
        repeat(2) { again ->
            chain = open()
            if (how == "missed" && again == 0) chain.missed(true, 8)
            chain.append(listOf(filler))
        }
        val view = open().view(100)
        out.put("lines", JSONArray(view.lines)).put("problem", view.problem ?: "")
        dir.deleteRecursively()
        return out
    }

    // a log of its own that cannot be given the entries of one change more than it can remember. three
    // other processes find all of them missing again; then there is a new one, which another process
    // finds missing too. "crowded": the log after that. then no journal has any of these, but one that
    // may have been counted, and later just a new one, that is found missing again: "room". then it is
    // cleared while a journal cannot be read, and that one is found missing once more: "cleared".
    private fun auditCounted(ctx: Context): JSONObject {
        val dir = File(ctx.cacheDir, "test-audit")
        dir.deleteRecursively()
        var chain = AuditChain(dir)
        val restart = { chain = AuditChain(dir) }
        val state = {
            chain.append(listOf(filler))
            json(chain.view(100))
        }
        state()
        val ids = (0..AuditChain.MAX_COUNTED).map { "%016x".format(Locale.ROOT, it) }
        for (id in ids) chain.missedChange(id, 5, fresh = true) { ids.toSet() }
        repeat(3) {
            restart()
            for (id in ids) chain.missedChange(id, 6, fresh = false) { ids.toSet() }
        }
        val more = "f".repeat(16)
        chain.missedChange(more, 7, fresh = true) { ids.toSet() + more }
        restart()
        chain.missedChange(more, 8, fresh = false) { ids.toSet() + more }
        val out = JSONObject().put("crowded", state())
        chain.missedChange(more, 9, fresh = false) { setOf(more) }
        val last = "e".repeat(16)
        chain.missedChange(last, 10, fresh = true) { setOf(last) }
        restart()
        chain.missedChange(last, 11, fresh = false) { setOf(last) }
        out.put("room", state())
        chain.clear(emptyList(), allRetired = false)
        restart()
        chain.missedChange(last, 12, fresh = false) { setOf(last) }
        out.put("cleared", state())
        dir.deleteRecursively()
        return out
    }

    // as many exports as there may be, to a file that takes nothing until it is let go. "busy": the ui
    // would say so. "refused": how many of three more are. "opened": how many files were asked for by
    // then. "saved": a client can be made and revoked meanwhile. "written": how many exports ended
    // well after that. "again": there can be another one then.
    private fun auditExports(ctx: Context): JSONObject {
        val release = CountDownLatch(1)
        val ended = CountDownLatch(AuditExport.MAX_EXPORTS)
        val opened = AtomicInteger()
        val written = AtomicInteger()
        val open = {
            opened.incrementAndGet()
            object : OutputStream() {
                override fun write(b: Int) {
                    release.await(4 * WAIT_S, TimeUnit.SECONDS)
                }
            }
        }
        val start = {
            AuditExport.start(ctx, open) { ok ->
                if (ok) written.incrementAndGet()
                ended.countDown()
            }
        }
        val out = JSONObject()
        try {
            repeat(AuditExport.MAX_EXPORTS) { check(start()) { "an export was refused" } }
            check(until { opened.get() == AuditExport.MAX_EXPORTS }) { "the exports did not begin" }
            out.put("busy", AuditExport.busy()).put("refused", (1..3).count { !start() })
            out.put("saved", TokenStore.revoke(ctx, mint(ctx, "duringexport").id)).put("opened", opened.get())
        } finally {
            release.countDown()
        }
        check(ended.await(WAIT_S, TimeUnit.SECONDS)) { "the exports did not end" }
        // a thread that has just ended one takes a moment until it can take another.
        return out.put("written", written.get())
            .put("again", until { AuditExport.start(ctx, { ByteArrayOutputStream() }) {} })
    }

    // run a command of a client (arg: its arguments), over a permit that is looked at before each
    // commit. the first time that its admission is in the audit log by then, this waits until only
    // `left` ms of the request's time are left (none if 0), or does not wait if that is null: that is
    // after the log was waited for, and before the command is admitted. "logged": it got that far.
    // the test has to answer the prompt, if there is one. what could be saved again is, afterwards:
    // "failures" is how much of it is still there.
    private fun lateApproval(ctx: Context, arg: (String) -> String, left: Long?): JSONObject {
        val id = arg("id")
        val record = TokenStore.list(ctx).first { it.id == id }
        val endBy = SystemClock.uptimeMillis() + APPROVAL_MS
        val admitted = listOf(AuditLog.APPROVED, AuditLog.ALLOWED).map { "\"outcome\":\"$it\"" }
        var logged = false
        val arrival = Access.Arrival(reachable = {
            if (!logged && AuditLog.view(ctx, AUDIT_SHOWN).lines.any { line -> id in line && admitted.any { it in line } }) {
                logged = true
                if (left != null) {
                    val spare = endBy - left - SystemClock.uptimeMillis()
                    check(left == 0L || spare >= 0) { "the prompt took too long" }
                    SystemClock.sleep(maxOf(0L, spare) + 1)
                }
            }
            true
        })
        val permit = checkNotNull(arrival.permit(ctx, Surface.HTTP)) { "http is off" }.forClient(ctx, record)
        val get = { k: String -> arg(k).ifEmpty { null } }
        val result = Commands.runGuarded(ctx, arg("command"), get, record, endBy, permit, endBy)
        Storage.retry(ctx)
        return JSONObject().put("logged", logged).put("ok", result.ok).put("error", result.error ?: "")
            .put("failures", Storage.failures().size)
    }

    // a log of its own with four segments, and two that were dropped before and cannot be deleted.
    // then an entry is changed: in the "middle", in the "newest" segment, there while the log is in
    // use ("running"), the first of the newest ("head"), or the first of every one ("heads"). it is
    // looked at twice, by a new process each time, unless it is "running". for each: how many of the
    // segments that are kept, and of the "retired" ones, are in an export, and if it is "bounded".
    private fun auditBounds(ctx: Context, how: String): JSONObject {
        val dir = File(ctx.cacheDir, "test-audit")
        dir.deleteRecursively()
        var deletes = true
        val open = { AuditChain(dir, 1_000, 4, delete = { deletes && it.delete() }) }
        val files = { dir.listFiles().orEmpty().filter { it.name.endsWith(".log") }.sortedBy { it.name } }
        var chain = open()
        repeat(100) { chain.append(listOf(filler)) }
        deletes = false
        while (files().size < 4 + 2) chain.append(listOf(filler))
        val retired = files().take(2)
        val kept = files().drop(2)
        val change = { file: File, from: String, to: String ->
            val text = file.readText()
            check(from in text) { "nothing to change" }
            file.writeText(text.replaceFirst(from, to))
        }
        when (how) {
            "middle" -> change(kept[1], "\"filler\":\"x", "\"filler\":\"y")
            "newest", "running" -> change(kept.last(), "\"filler\":\"x", "\"filler\":\"y")
            "head" -> change(kept.last(), "\"k\":\"log_segment\"", "\"k\":\"log_changed\"")
            "heads" -> for (file in files()) change(file, "\"k\":\"log_segment\"", "\"k\":\"log_changed\"")
            else -> throw IllegalArgumentException("unknown damage: $how")
        }
        val views = JSONArray()
        repeat(2) {
            if (how != "running") chain = open()
            val copy = ByteArrayOutputStream()
            val view = chain.view(0, copy)
            val text = String(copy.toByteArray(), Charsets.UTF_8)
            views.put(JSONObject().put("problem", view.problem ?: "").put("bounded", view.bounded)
                .put("kept", kept.count { it.readText() in text }).put("retired", retired.count { it.readText() in text }))
        }
        dir.deleteRecursively()
        return JSONObject().put("views", views)
    }

    // hand the log two changes, as from the journals of an earlier run: one that it lacks, while its
    // files cannot be read, and one that it has. then: what comes once they can be read: the other
    // "journal", as many entries as drop all there was ("rotation"), or just the next "entry".
    // "failing": that is noticed. "admitted": whether a command of the client is let through
    // meanwhile; "after": and in the end.
    private fun failedLookup(ctx: Context, id: String, then: String): JSONObject {
        val record = TokenStore.list(ctx).first { it.id == id }
        val admit = {
            AuditLog.Command(ctx, record, "http", Cmd.PACKAGES, Defaults.NO_DEADLINE).log(AuditLog.ALLOWED)
        }
        val readable = { value: Boolean ->
            for (file in auditFiles(ctx)) check(file.setReadable(value)) { "could not change ${file.name}" }
        }
        val lost = AuditLog.change("lost_change", "journal" to "switches")
        val there = AuditLog.change("logged_change", "journal" to "clients")
        AuditLog.changed(ctx, listOf(there))
        onWriter { }
        val out = JSONObject()
        readable(false)
        try {
            AuditLog.recover(ctx, AuditLog.Journal.SWITCHES, listOf(lost))
            onWriter { }
            out.put("failing", AuditLog.failing).put("admitted", admit())
        } finally {
            readable(true)
        }
        when (then) {
            "journal" ->
                AuditLog.recover(ctx, AuditLog.Journal.CLIENTS, AuditLog.decode(AuditLog.encode(listOf(there))))
            "rotation" -> turnOverAudit()
            "entry" -> {}
            else -> throw IllegalArgumentException("unknown event: $then")
        }
        return out.put("after", admit()).put("failing_after", AuditLog.failing)
    }

    // make the journal of the switches something that the app never writes. it does not notice
    // until it is restarted.
    private fun damageSwitches(ctx: Context, how: String) {
        val edit = ctx.getSharedPreferences(SWITCHES, Context.MODE_PRIVATE).edit()
        when (how) {
            "json" -> edit.putString("journal", BROKEN)
            "entry" -> edit.putString("journal", "[\"$BROKEN\"]")
            "type" -> edit.putBoolean("journal", true)
            else -> throw IllegalArgumentException("unknown damage: $how")
        }
        check(edit.commit()) { "not on disk" }
    }

    private fun switchesFile(ctx: Context) = File(ctx.dataDir, "shared_prefs/$SWITCHES.xml")

    // android can still read its preference files, but not replace them, also after a restart.
    private fun lockSwitches(ctx: Context, locked: Boolean) =
        check(checkNotNull(switchesFile(ctx).parentFile).setWritable(!locked)) { "could not change the directory" }

    // whether what damageSwitches did is still in the file, whatever the app has in memory.
    private fun switchesDamaged(ctx: Context): Boolean =
        switchesFile(ctx).readText().let { BROKEN in it || "<boolean name=\"journal\"" in it }

    // a log of its own, whose newest file is full, so that the next entry goes into a new one. then
    // that file is changed behind its back. "refused": the next entry is not taken. "files": there
    // is no new file. "problem": what the log says once the file is as it was, after a restart.
    private fun auditDamageAtRotation(ctx: Context, how: String): JSONObject {
        val dir = File(ctx.cacheDir, "test-audit")
        val chain = smallLog(dir)
        val files = { dir.listFiles().orEmpty().filter { it.name.endsWith(".log") }.sortedBy { it.name } }
        while (files().last().length() < 1_000) chain.append(listOf(filler))
        val before = files()
        val file = before.last()
        val content = file.readBytes()
        when (how) {
            "shortened" -> file.writeText(file.readText().trimEnd('\n').substringBeforeLast('\n') + "\n")
            "lengthened" -> file.appendText("x\n")
            "removed" -> check(file.delete()) { "could not delete it" }
            "nothing" -> {}
            else -> throw IllegalArgumentException("unknown damage: $how")
        }
        val refused = try {
            chain.append(listOf(filler))
            false
        } catch (_: AuditChain.Damaged) {
            true
        }
        val added = (files() - before.toSet()).size
        if (refused) file.writeBytes(content)
        val out = JSONObject().put("refused", refused).put("added", added)
            .put("problem", AuditChain(dir, 1_000, 4).view(1).problem ?: "")
        dir.deleteRecursively()
        return out
    }

    // keep the one thread behind a field of the app busy, as a slow disk or a busy device would.
    // the app has no way to do that, so this reaches in for the thread. the field is static, also
    // if it is that of an object or a companion.
    private fun stall(owner: Class<*>, name: String, ms: Long) =
        (static(owner, name) as Executor).execute { Thread.sleep(ms) }

    private fun static(owner: Class<*>, name: String): Any? =
        owner.getDeclaredField(name).apply { isAccessible = true }.get(null)

    // on the one thread that uses the files of the audit log.
    private fun <T> onWriter(block: () -> T): T {
        val task = FutureTask(Callable { block() })
        (static(AuditLog::class.java, "writer") as Executor).execute(task)
        return task.get(4 * WAIT_S, TimeUnit.SECONDS)
    }

    // clear the log at the worst moment of a start: the clients are in force, but the audit log has
    // not been handed what is in either journal. a start is over long before a test gets here, so
    // the app is put back to that moment, and what the start has left to do is done by hand, in
    // its order: the clients' journal with `saving` held, and then that of the switches. "waited":
    // clearing was held up until the first of them. the journals need to have old changes.
    private fun clearDuringStart(ctx: Context): JSONObject {
        @Suppress("UNCHECKED_CAST")
        val filed = static(Storage::class.java, "filed") as List<AuditLog.Change>
        check(filed.isNotEmpty()) { "nothing in the journal" }
        for (name in listOf("tried", "unchecked", "pending")) {
            val known = static(AuditLog::class.java, name) as MutableCollection<*>
            onWriter { known.clear() }
        }
        Access.exclusive {
            AppState::class.java.getDeclaredField("journal").apply { isAccessible = true }.set(null, null)
        }
        val clearing = FutureTask(Callable { AuditLog.clear(ctx) })
        val thread = Thread(clearing)
        val firstEntry = { onWriter { auditFiles(ctx).first().useLines { it.first() } } }
        val old = firstEntry()
        val waited = synchronized(checkNotNull(static(Storage::class.java, "saving"))) {
            thread.start()
            until { thread.state == Thread.State.BLOCKED || thread.state == Thread.State.TERMINATED }
            // the new log may not have been begun by now.
            val held = thread.state == Thread.State.BLOCKED && firstEntry() == old
            AuditLog.recover(ctx, AuditLog.Journal.CLIENTS, filed)
            held
        }
        AppState.recover(ctx)
        clearing.get(WAIT_S, TimeUnit.SECONDS)
        return JSONObject().put("waited", waited)
    }

    // from here on the app's own log has small segments, until a restart, and so many entries are
    // added that all there was before is dropped. returns the state of the log.
    private fun turnOverAudit(): JSONObject = onWriter {
        val chain = checkNotNull(static(AuditLog::class.java, "chain")) { "the log is not in use" } as AuditChain
        val field = { name: String -> AuditChain::class.java.getDeclaredField(name).apply { isAccessible = true } }
        field("segmentBytes").setLong(chain, 1_000)
        field("maxSegments").setInt(chain, 4)
        repeat(60) { chain.append(listOf(filler)) }
        json(chain.view(0))
    }

    // a log of its own, that is not told yet what has to be kept: "unknown". then it is: "known".
    private fun auditKeptUntilKnown(ctx: Context): JSONObject {
        val dir = File(ctx.cacheDir, "test-audit")
        dir.deleteRecursively()
        var keep: List<String>? = null
        val chain = AuditChain(dir, 1_000, 4) { keep }
        val add = { repeat(60) { chain.append(listOf(filler)) } }
        val state = { json(chain.view(0)).put("files", dir.listFiles().orEmpty().count { it.name.endsWith(".log") }) }
        add()
        val out = JSONObject().put("unknown", state())
        keep = listOf("change:0123")
        add()
        out.put("known", state()).put("found", JSONArray(chain.found(listOf("change:0123", "change:4567"))))
        dir.deleteRecursively()
        return out
    }

    // requests of a client that are let through, and then cannot be put to the user after all, as
    // when its grant goes in between.
    private fun followUps(ctx: Context, id: String): JSONObject {
        val record = TokenStore.list(ctx).first { it.id == id }
        repeat(3) {
            val entry = AuditLog.Command(ctx, record, "http", Cmd.PACKAGES, Defaults.NO_DEADLINE)
            entry.target = Permissions.TARGET_ANY
            check(entry.log(AuditLog.ALLOWED) && entry.log(AuditLog.NOT_ASKED)) { "not logged" }
        }
        return JSONObject()
    }

    // clear the log, and die when the new one counts, but the journal still has the old changes.
    // to be used with hook_then_die, though it never gets that far.
    private fun dieInClear(ctx: Context): JSONObject {
        AuditLog.clear(FaultyStorage(ctx, { _, _ -> false }, before = { Process.killProcess(Process.myPid()) }))
        throw IllegalStateException("still alive")
    }

    // the kinds of changes that are in the two journals, that of the clients as it is on disk.
    private fun journals(ctx: Context): JSONObject {
        val kinds = { arr: JSONArray -> JSONArray((0 until arr.length()).map { arr.getJSONObject(it).getString("k") }) }
        val switches = ctx.getSharedPreferences(SWITCHES, Context.MODE_PRIVATE).getString("journal", null) ?: "[]"
        return JSONObject()
            .put("clients", kinds(Storage.contents(stateFile(ctx).readBytes()).all.getJSONArray("journal")))
            .put("switches", kinds(JSONArray(switches)))
    }

    // give a client allow-all, and die as soon as that is in the file, so before the audit log
    // hears of it. to be used with hook_then_die, though it never gets that far.
    private fun dieBeforeAudit(ctx: Context, id: String): JSONObject {
        val dying = FaultyStorage(ctx, { _, _ -> false }) { step ->
            if (step == Step.LAND) Process.killProcess(Process.myPid())
        }
        TokenStore.setMode(dying, id, Defaults.MODE_ALLOW_ALL)
        throw IllegalStateException("still alive")
    }

    // remember an answer, as Commands.ask does.
    private fun answer(ctx: Context, id: String, cls: String, target: String, allow: Boolean) =
        Permissions.saveAnswer(ctx, Access.exclusive { Permissions.remember(ctx, id, cls, target, allow, { true }) })

    private fun revokeGrants(ctx: Context, id: String) {
        for (r in Permissions.rules(ctx, id)) Permissions.revoke(ctx, id, r.id)
    }

    private fun mint(ctx: Context, label: String) =
        checkNotNull(TokenStore.mintLegacy(ctx, label)) { "the new client was cancelled" }

    // remember four answers, while the random ids of the denials first come out as that of an
    // approval: one in force, and one that is not saved yet.
    private fun collidingIds(ctx: Context, id: String): JSONObject {
        val fresh = { UUID.randomUUID().toString() }
        val remember = { target: String, allow: Boolean, ids: List<String> ->
            val draws = ids.iterator()
            Access.exclusive { Permissions.remember(ctx, id, ActionClass.LAUNCH, target, allow, { true }) { draws.next() } }
        }
        val first = fresh()
        val second = fresh()
        Permissions.saveAnswer(ctx, remember("approved.app", true, listOf(first)))
        Permissions.saveAnswer(ctx, remember("denied.app", false, listOf(first, first, fresh())))
        val offered = remember("offered.app", true, listOf(second))
        Permissions.saveAnswer(ctx, remember("refused.app", false, listOf(second, fresh())))
        Permissions.saveAnswer(ctx, offered)
        val out = JSONObject()
        for (r in Permissions.rules(ctx, id)) out.put(r.target, r.id)
        return out
    }

    // revoke a client, and make four, while their random ids first come out as one that was
    // given out before: that of the revoked client, of one in force, and of one that is not
    // saved yet.
    private fun collidingClients(ctx: Context, revoked: String): JSONObject {
        val fresh = { UUID.randomUUID().toString() }
        val begin = { label: String, ids: List<String> ->
            val draws = ids.iterator()
            TokenStore.beginMintLegacy(ctx, label) { draws.next() }
        }
        check(TokenStore.revoke(ctx, revoked)) { "no such client" }
        val first = fresh()
        val second = fresh()
        val out = JSONObject()
        val save: (() -> TokenStore.Record?) -> JSONObject = { mint ->
            val record = checkNotNull(mint()) { "the new client was cancelled" }
            out.put(record.label, JSONObject().put("id", record.id).put("token", record.token))
        }
        save(begin("afterrevoked", listOf(revoked, first)))
        save(begin("besidesaved", listOf(first, first, fresh())))
        val offered = begin("offered", listOf(second))
        save(begin("besideoffered", listOf(second, fresh())))
        save(offered)
        return out
    }

    // with a damaged file: put the good one back and "save again", and make a new client with
    // the id of a saved one while that is read: the file has been read by then, but its
    // clients are not in force. the new client is saved only after that. "recovered": whether
    // the saved client was in force before that save. "result": how that save ended.
    // "written": how often a file was written for it.
    private fun collidingRecovery(ctx: Context, id: String): JSONObject {
        check(Storage.problem() == Storage.Problem.UNREADABLE) { "the clients can be read" }
        repair(ctx)
        var written = 0
        val counting = FaultyStorage(ctx, { _, _ -> false }, before = { step -> if (step == Step.PREPARE) written++ })
        var save: (() -> TokenStore.Record?)? = null
        // find syncs the directory after it has read the file, and before read puts it in force.
        Storage.retry(FaultyStorage(ctx, { _, _ -> false }, before = { step ->
            if (step == Step.SYNC && save == null) {
                check(TokenStore.list(ctx).isEmpty()) { "the clients are in force already" }
                val draws = listOf(id).iterator()  // drawing again would fail
                save = TokenStore.beginMintLegacy(counting, "collidingclient") { draws.next() }
            }
        }))
        val mint = checkNotNull(save) { "nothing was read" }
        val recovered = TokenStore.list(ctx).count { it.id == id } == 1
        val result = try {
            if (mint() != null) "minted" else "cancelled"
        } catch (_: Storage.NotSaved) {
            "failed"
        }
        return JSONObject().put("recovered", recovered).put("result", result).put("written", written)
            .put("failures", Storage.failures().size)
    }

    // make a new client (by: legacy or pair), and revoke all after the step `during` of
    // saving it, if given. "minted": whether the caller got a token.
    private fun cancelledMint(ctx: Context, by: String, during: Step?): JSONObject {
        var saveClear: (() -> Unit)? = null
        val slow = FaultyStorage(ctx, { _, _ -> false }) { step ->
            // on a thread of its own, as from the ui: it hangs if the save has the lock.
            if (saveClear == null && step == during) saveClear = onOwnThread { TokenStore.beginClear(ctx) }
        }
        val record = when (by) {
            "legacy" -> TokenStore.mintLegacy(slow, "cancelled")
            "pair" -> {
                val permit = checkNotNull(Access.Arrival().permit(ctx, Surface.HTTP)) { "http is off" }
                val now = System.currentTimeMillis()
                val code = startPairing(ctx, now)
                try {
                    checkNotNull(TokenStore.redeem(permit, slow, code, now, "cancelled")) { "bad code" }
                } catch (_: Access.Revoked) {
                    null
                }
            }
            else -> throw IllegalArgumentException("unknown way: $by")
        }
        check((saveClear != null) == (during != null)) { "$during was not reached" }
        saveClear?.invoke()
        return JSONObject().put("minted", record != null)
            .put("valid", record != null && TokenStore.verify(ctx, record.token))
            .put("failures", Storage.failures().size)
    }

    private fun step(name: String): Step? = if (name.isEmpty()) null else Step.valueOf(name)

    private fun stateFile(ctx: Context) = File(ctx.filesDir, StateFile.NAME)

    private fun backup(ctx: Context) = File(ctx.filesDir, "test-backup")

    private fun anchorFile(ctx: Context) = File(ctx.dataDir, Anchor.NAME)

    private fun anchorBackup(ctx: Context) = File(ctx.filesDir, "test-anchor-backup")

    // a copy of the file as it once was, for put_file_back.
    private fun kept(ctx: Context) = File(ctx.filesDir, "test-kept")

    // a good copy of the file and of its anchor, for repair.
    private fun keepGood(ctx: Context) {
        stateFile(ctx).copyTo(backup(ctx), overwrite = true)
        anchorFile(ctx).copyTo(anchorBackup(ctx), overwrite = true)
    }

    // let a file that was made up here count, so that it is refused, if at all, for what is in it.
    private fun accept(ctx: Context, content: ByteArray) = Anchor(ctx.dataDir).pin(sha256(content))

    // die right before a step of saving that a client is revoked, or renewed, or that the user takes
    // the clock for right. to be used with
    // hook_then_die, though it never gets that far.
    private fun dieInSave(ctx: Context, change: String, id: String, before: Step): JSONObject {
        val dying = FaultyStorage(ctx, { _, _ -> false }, before = { step ->
            if (step == before) Process.killProcess(Process.myPid())
        })
        when (change) {
            "revoke" -> TokenStore.revoke(dying, id)
            "renew" -> TokenStore.renew(dying, id)
            "trust_clock" -> TokenStore.trustClock(dying)
            else -> throw IllegalArgumentException("unknown change: $change")
        }
        throw IllegalStateException("still alive")
    }

    // the token of a request in progress runs out, and is renewed before the request goes on.
    // "before": the request could act until then. "committed", "sent": whether it can act, or be
    // answered, after that. "new": whether a request that comes in then can.
    private fun lateRenewal(ctx: Context, id: String): JSONObject {
        expire(ctx, id, RUNS_OUT_MS)
        val record = TokenStore.list(ctx).first { it.id == id }
        val permit = { r: TokenStore.Record ->
            checkNotNull(Access.Arrival().permit(ctx, Surface.HTTP)) { "http is off" }.forClient(ctx, r)
        }
        val works = { act: () -> Unit -> try { act(); true } catch (_: Access.Revoked) { false } }
        val late = permit(record)
        val out = JSONObject().put("before", works { late.check() })
        Thread.sleep(maxOf(0L, record.expires - System.currentTimeMillis()) + 1)
        check(TokenStore.renew(ctx, id)) { "no such client" }
        return out.put("committed", works { late.commit { } }).put("sent", works { late.deliver({}) {} })
            .put("new", works { permit(TokenStore.list(ctx).first { it.id == id }).check() })
    }

    private fun startPairing(ctx: Context, now: Long): String =
        checkNotNull(TokenStore.startPairing(ctx, now)) { "the clock is behind" }

    // have the app believe that it saw that time so many ms ago, and that this is what it has saved.
    // it has no way to do that, and the device's clock is not for a test to set, so this reaches in.
    private fun seen(wall: Long, agoMs: Long = 0) {
        val field = { name: String -> WallClock::class.java.getDeclaredField(name).apply { isAccessible = true } }
        val long = checkNotNull(Long::class.javaPrimitiveType)
        val mark = field("mark").type.getDeclaredConstructor(long, long).apply { isAccessible = true }
            .newInstance(wall, SystemClock.elapsedRealtime() - agoMs)
        synchronized(checkNotNull(static(WallClock::class.java, "lock"))) {
            field("mark").set(null, mark)
            field("due").setLong(null, wall + Defaults.CLOCK_SAVE_MS)
        }
    }

    // on the one thread that writes the time seen: whatever it had to do before is done then.
    private fun <T> onClockWriter(block: () -> T): T {
        val task = FutureTask(Callable { block() })
        (static(WallClock::class.java, "writer") as Executor).execute(task)
        return task.get(WAIT_S, TimeUnit.SECONDS)
    }

    // the clock was set back by `back` ms, and the app has been running for that many hours since,
    // and is asked now. "caught_up": the clock is no longer far behind what was saved when it was set
    // back, so a restart that knew only that would let everybody in. "behind": what the app says.
    private fun blockedFor(ctx: Context, hours: Long, back: Long): JSONObject {
        val ran = hours * HOUR_MS
        val now = System.currentTimeMillis()
        val before = now - ran + back
        onClockWriter { clockSeen(ctx, before - now) }
        seen(before, agoMs = ran)
        val behind = WallClock.behind(System.currentTimeMillis())
        onClockWriter { }
        return JSONObject().put("caught_up", now >= before - Defaults.CLOCK_BACK_MS).put("behind", behind)
    }

    // whether a client's token would work if the clock was set back by that many ms now. "by_time":
    // whether it would if only the time of its end counted.
    private fun validEarlier(ctx: Context, id: String, ms: Long): JSONObject {
        val record = TokenStore.list(ctx).first { it.id == id }
        val at = System.currentTimeMillis() - ms
        return JSONObject().put("valid", record.valid(at)).put("by_time", at < record.expires)
    }

    // renew a client, but not have that saved before the clock was set back. how: "begun", it was on
    // its way, and "failed", it could not be saved, and is tried again: both after the user has said
    // that the clock is right. "behind": on its way, and they have not. "renewed": what the renewal
    // reports. "failures": what is still listed as failed.
    private fun staleRenewal(ctx: Context, id: String, how: String): JSONObject {
        check(how in listOf("begun", "failed", "behind")) { "unknown way: $how" }
        var renewed = false
        val renew = TokenStore.beginRenew(if (how == "failed") FaultyStorage(ctx, { step, _ -> step == Step.PREPARE }) else ctx, id)
        if (how == "failed") {
            try { renew() } catch (_: Storage.NotSaved) {}
            check(Storage.failures().size == 1) { "nothing to try again" }
        }
        seen(System.currentTimeMillis() + 2 * DAY_MS)
        try {
            if (how != "behind") check(TokenStore.trustClock(ctx)) { "the clock is not trusted" }
            if (how == "failed") Storage.retry(ctx) else renewed = renew()
        } finally {
            if (how == "behind") seen(System.currentTimeMillis())
        }
        val record = TokenStore.list(ctx).first { it.id == id }
        return JSONObject().put("renewed", renewed).put("valid", record.valid(System.currentTimeMillis()))
            .put("failures", Storage.failures().size)
    }

    // the clock is set back while a pairing window is open, and a client comes with the right code.
    // then the user tries each other way to add or renew a client. "ended": how many tokens have
    // ended by all that. the clock is right again afterwards.
    private fun pairWhileBehind(ctx: Context): JSONObject {
        val permit = checkNotNull(Access.Arrival().permit(ctx, Surface.HTTP)) { "http is off" }
        val code = startPairing(ctx, System.currentTimeMillis())
        val before = TokenStore.list(ctx)
        seen(System.currentTimeMillis() + 2 * DAY_MS)
        try {
            val now = System.currentTimeMillis()
            return JSONObject().put("paired", TokenStore.redeem(permit, ctx, code, now, "behind") != null)
                .put("window", TokenStore.pairingActive(now))
                .put("opened", TokenStore.startPairing(ctx, now) != null)
                .put("minted", TokenStore.mintLegacy(ctx, "behind") != null)
                .put("renewed", TokenStore.renew(ctx, before.first().id))
                .put("behind", WallClock.behind(now))
                .put("ended", TokenStore.list(ctx).count { it.ended })
                .put("unchanged", TokenStore.list(ctx) == before)
        } finally {
            seen(System.currentTimeMillis())
        }
    }

    // Interrupt a real response between execution and transport admission.
    private fun delivery(ctx: Context, id: String, how: String, command: String): JSONObject {
        check(command in setOf(Cmd.DUMP, Cmd.SCREENSHOT, Cmd.PACKAGES))
        val record = TokenStore.list(ctx).first { it.id == id }
        val permit = checkNotNull(Access.Arrival(Access.Generation()).permit(ctx, Surface.HTTP)).forClient(ctx, record)
        val result = Commands.runGuarded(ctx, command, { null }, record,
            SystemClock.uptimeMillis() + APPROVAL_MS, permit)
        when (how) {
            "pause" -> Sessions.pause()
            "stop" -> Sessions.stop(ctx, id)
            "surface" -> offAndOn(ctx, "http")
            "control" -> Unit
            else -> error("unknown interruption")
        }
        var sent = false
        try {
            permit.deliver({}) { sent = true }
        } catch (_: Access.Revoked) {
            // Expected for every interruption.
        } finally {
            if (how == "pause") Sessions.stop(ctx, id)
            MimicService.instance?.refreshControls()
        }
        return JSONObject().put("ok", result.ok).put("sent", sent)
    }

    // the app can still read its file, but not replace it, also after a restart.
    private fun breakStorage(ctx: Context, broken: Boolean) =
        check(ctx.filesDir.setWritable(!broken)) { "could not change the files directory" }

    // put what is in force where, and as, it was kept before there was a StateFile, and keep
    // a good copy of that file for repair. beside: leave the file itself, and its anchor, too. the
    // app does not notice until it is restarted.
    private fun oldFormat(ctx: Context, how: String, beside: Boolean) {
        keepGood(ctx)
        writeOld(ctx)
        when (how) {
            "whole" -> {}
            // not even xml: the app must not go by what is in it.
            "cut" -> oldFile(ctx, OLD_CLIENTS).writeText("<map><string name=\"tok")
            "grants" -> check(oldFile(ctx, OLD_CLIENTS).delete()) { "there were no old clients" }
            // as after a crash while android was writing them.
            "backup" -> for (name in OLD) check(oldFile(ctx, name).renameTo(oldBackup(ctx, name))) {
                "could not leave a backup"
            }
            else -> throw IllegalArgumentException("unknown old format: $how")
        }
        if (!beside) check(stateFile(ctx).delete() && anchorFile(ctx).delete()) { "there was no file, or no anchor" }
    }

    private fun oldFile(ctx: Context, name: String) = File(ctx.dataDir, "shared_prefs/$name.xml")

    private fun oldBackup(ctx: Context, name: String) = File("${oldFile(ctx, name).path}.bak")

    private fun writeOld(ctx: Context) {
        val state = Storage.state(ctx)
        val clients = ctx.getSharedPreferences(OLD_CLIENTS, Context.MODE_PRIVATE).edit().clear()
            .putString("tokens", TokenStore.encode(state.clients).toString())
        val rules = ctx.getSharedPreferences(OLD_RULES, Context.MODE_PRIVATE).edit().clear()
        for ((id, list) in state.rules) rules.putString("rules:$id", Permissions.encode(list).toString())
        check(clients.commit() && rules.commit()) { "could not write the old files" }
    }

    // damage the file, and keep a good copy for repair. good files in the old format are
    // there too: they must not be used instead. the anchor has the damaged file, so that this alone
    // does not keep everybody out.
    private fun damage(ctx: Context, how: String) {
        val file = stateFile(ctx)
        keepGood(ctx)
        writeOld(ctx)
        val content = file.readBytes()
        val text = String(content, Charsets.UTF_8)
        val damaged = when (how) {
            "empty" -> ByteArray(0)
            "cut" -> content.copyOf(content.size / 2)
            // still json: the hash tells.
            "changed" -> text.replaceFirst("\"version\":2", "\"version\":3")
                .also { check(it != text) { "nothing to change" } }.toByteArray(Charsets.UTF_8)
            // the hash is right: only the key tells.
            "resealed" -> resealed(text)
            // the file is as it was. the good copy cannot be encrypted then, or it would be lost too,
            // and one that is not encrypted counts only without an anchor.
            "lost_key" -> {
                backup(ctx).writeBytes(plain(content, 0))
                check(anchorBackup(ctx).delete()) { "there was no anchor" }
                keys().deleteEntry(Vault.ALIAS)
                content
            }
            "no_expiry", "no_ended", "same_id", "same_subject", "same_client" -> ambiguous(content, how)
            else -> throw IllegalArgumentException("unknown damage: $how")
        }
        file.writeBytes(damaged)
        accept(ctx, damaged)
    }

    private fun keys() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun hashed(json: String): ByteArray =
        (sha256(json.toByteArray(Charsets.UTF_8)) + "\n" + json).toByteArray(Charsets.UTF_8)

    // the first byte of what is encrypted is another one.
    private fun resealed(text: String): ByteArray {
        val all = JSONObject(text.substringAfter('\n'))
        val sealed = all.getJSONObject("sealed")
        val data = Base64.decode(sealed.getString("data"), Base64.NO_WRAP)
        data[0] = (data[0].toInt() xor 1).toByte()
        sealed.put("data", Base64.encodeToString(data, Base64.NO_WRAP))
        return hashed(all.toString())
    }

    // the same as an earlier version of the app would have saved it: not encrypted, and with no
    // word of when a token expires. each was made that many days before it really was.
    private fun plain(content: ByteArray, days: Long): ByteArray {
        val all = Storage.contents(content).all.put("version", 1)
        val clients = all.getJSONArray("clients")
        for (i in 0 until clients.length()) clients.getJSONObject(i).let {
            it.remove("expires")
            it.remove("ended")
            it.put("created", it.getLong("created") - days * DAY_MS)
        }
        return hashed(all.toString())
    }

    // leave such a file, and a good copy for repair. the app does not notice until it is restarted.
    // again: the anchor stays, as when somebody puts that file there after it was replaced once.
    // otherwise there is none, since the earlier version made none.
    private fun leavePlain(ctx: Context, days: Long, again: Boolean) {
        val file = stateFile(ctx)
        keepGood(ctx)
        file.writeBytes(plain(file.readBytes(), days))
        if (!again) check(anchorFile(ctx).delete()) { "there was no anchor" }
    }

    // leave what there is if the app dies while it replaces such a file with an encrypted one, before
    // that has got its name (LAND), or after, and before only that counts (PIN). a start cannot be
    // made to die there, so this is put together by hand.
    private fun interrupted(ctx: Context, before: Step) {
        val file = stateFile(ctx)
        keepGood(ctx)
        val encrypted = file.readBytes()
        val old = plain(encrypted, 0)
        Anchor(ctx.dataDir).expect(listOf(sha256(old), sha256(encrypted)))
        when (before) {
            Step.LAND -> file.writeBytes(old)
            Step.PIN -> {}
            else -> throw IllegalArgumentException("nothing to tell apart: $before")
        }
    }

    // let a client's token end that many ms from now, and save that.
    private fun expire(ctx: Context, id: String, ms: Long) {
        val expires = System.currentTimeMillis() + ms
        Access.exclusive {
            Storage.take(ctx, { false }) { s ->
                s.copy(clients = s.clients.map { if (it.id == id) it.copy(expires = expires) else it })
            }
        }
        Storage.save(ctx)
    }

    // offer an approval whose new file is written, and expected by the anchor, but never gets its
    // place. how: "overruled", it is withdrawn before that; "unnamed", the rename fails; "unrestored",
    // and the anchor cannot be put back either; "unsynced", the anchor is renamed but not synced;
    // "overruled_unread", "unnamed_unread": the file in place cannot be read just then. then
    // save again, with nothing changed. "given": how the offer ended. "before", "after": how many
    // contents the anchor has before and after that save. "counts": whether the abandoned one is
    // among them then. it is kept for put_file_back.
    private fun abandoned(ctx: Context, id: String, target: String, how: String): JSONObject {
        check(how in listOf("overruled", "unnamed", "unrestored", "unsynced", "overruled_unread", "unnamed_unread")) {
            "unknown way: $how"
        }
        val answer = Access.exclusive { Permissions.remember(ctx, id, ActionClass.LAUNCH, target, true, { true }) }
        val approval = checkNotNull(answer.approval) { "that is no offer" }
        val faulty = FaultyStorage(ctx, fails = { step, number ->
            when (how) {
                "unnamed" -> step == Step.LAND
                "unrestored" -> step == Step.LAND || (step == Step.EXPECT && number == 2)
                "unsynced" -> step == Step.ANCHOR_SYNC
                "overruled_unread" -> step == Step.READ
                "unnamed_unread" -> step == Step.LAND || step == Step.READ
                else -> false
            }
        }) { step ->
            if (step == Step.PREPARE) File(ctx.filesDir, "${StateFile.NAME}.new").copyTo(kept(ctx), overwrite = true)
            if (step == Step.EXPECT && how.startsWith("overruled")) Storage.withdraw(approval)
        }
        val given = try { Storage.give(faulty, approval).name } catch (_: Storage.NotSaved) { "FAILED" }
        Storage.dismissFailures()
        val prints = { synchronized(checkNotNull(static(Storage::class.java, "saving"))) { Anchor(ctx.dataDir).read().orEmpty() } }
        val before = prints()
        Storage.save(ctx)
        val after = prints()
        return JSONObject().put("given", given).put("before", before.size).put("after", after.size)
            .put("counts", sha256(kept(ctx).readBytes()) in after)
    }

    // read the file as a start does, when the anchor has only that one, but its directory cannot be
    // synced. a start cannot be given a faulty disk, so this calls what it calls, and then again as
    // it should be. empty: with other directories, where nothing was saved yet but for the rest of a
    // first save by an earlier version. "always", "once": whether the file counts as safe if the sync
    // fails each time, or only the first. "control": if it works. "rest": whether that file is there.
    private fun startUnsynced(ctx: Context, empty: Boolean): JSONObject {
        val place = File(ctx.cacheDir, "test-empty")
        place.deleteRecursively()
        val base = if (empty) Elsewhere(ctx, place) else ctx
        val rest = File(base.filesDir, "${StateFile.NAME}.new")
        if (empty) rest.writeText("{\"clients\":[{\"t\":\"plain\"}]}")
        val find = Storage::class.java.getDeclaredMethod("find", Context::class.java).apply { isAccessible = true }
        val start = { fails: (Step, Int) -> Boolean ->
            find.invoke(Storage, FaultyStorage(base, fails))
            static(Storage::class.java, "synced") == true
        }
        // reading the journal again makes other objects of it, which nobody would ever mark as done.
        val filed = Storage::class.java.getDeclaredField("filed").apply { isAccessible = true }
        return synchronized(checkNotNull(static(Storage::class.java, "saving"))) {
            val journal = filed.get(null)
            try {
                JSONObject().put("control", start { _, _ -> false })
                    .put("always", start { step, _ -> step == Step.ANCHOR_SYNC })
                    .put("once", start { step, number -> step == Step.ANCHOR_SYNC && number == 1 })
                    .put("rest", empty && rest.exists())
            } finally {
                find.invoke(Storage, ctx)
                filed.set(null, journal)
                place.deleteRecursively()
            }
        }
    }

    // the same app, with its files in another directory.
    private class Elsewhere(base: Context, private val dir: File) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getDataDir(): File = dir
        override fun getFilesDir(): File = File(dir, "files").apply { mkdirs() }
    }

    // leave what there is if the clock was that far ahead when the app ran last, and was set back
    // since, or, without a number, a damaged file. the app does not notice until it is restarted.
    private fun clockSeen(ctx: Context, ahead: Long?) {
        val file = StateFile(ctx.dataDir, WallClock.NAME)
        file.prepare(if (ahead == null) "damaged".toByteArray() else WallClock.encode(System.currentTimeMillis() + ahead))
        file.land()
        file.sync()
    }

    // copy something as a token is, for so long, and then, if given, something else as an address
    // is, or as another app would copy it (foreign). replayed: that app has put the marks of the
    // first copy on its own. "sensitive": as android has it right after the first. the app has to be
    // in front.
    private fun copySecret(ctx: Context, ms: Long, then: String, foreign: String, replayed: Boolean): JSONObject {
        val main = Handler(Looper.getMainLooper())
        val copy = FutureTask(Callable {
            Clipboard.copySecret(ctx, "test-secret", ms)
            val clipboard = ctx.getSystemService(ClipboardManager::class.java)
            val marks = clipboard.primaryClipDescription?.extras
            val sensitive = marks?.getBoolean("android.content.extra.IS_SENSITIVE") == true
            if (then.isNotEmpty()) Clipboard.copy(ctx, then)
            if (foreign.isNotEmpty()) {
                val clip = ClipData.newPlainText("", foreign)
                if (replayed) clip.description.extras = checkNotNull(marks) { "there were no marks" }
                clipboard.setPrimaryClip(clip)
            }
            sensitive
        })
        main.post(copy)
        return JSONObject().put("sensitive", copy.get(WAIT_S, TimeUnit.SECONDS))
    }

    // the same content, encrypted and with a hash that is right, but with one more rule, the
    // opposite of one that is there, which has the id of that rule or is about the same thing; or
    // with one more client, which has the id of another; or a client does not say when it expires, or
    // whether it has ended.
    private fun ambiguous(content: ByteArray, how: String): ByteArray {
        val all = Storage.contents(content).all
        if (how == "no_expiry" || how == "no_ended") {
            all.getJSONArray("clients").getJSONObject(0).remove(if (how == "no_expiry") "expires" else "ended")
        } else if (how == "same_client") {
            val clients = all.getJSONArray("clients")
            clients.put(JSONObject(clients.getJSONObject(0).toString()).put("t", "other"))
        } else {
            val rules = all.getJSONObject("rules")
            val list = rules.getJSONArray(rules.keys().next())
            val rule = list.getJSONObject(0)
            val other = JSONObject(rule.toString()).put("allow", !rule.getBoolean("allow"))
            list.put(if (how == "same_id") other.put("target", "other.app") else other.put("id", "other"))
        }
        return Storage.pack(all)
    }

    // put the good copy back, and its anchor if it had one, without files in the old format, which
    // the app would leave there.
    private fun repair(ctx: Context) {
        for (name in OLD) check(ctx.deleteSharedPreferences(name)) { "could not delete $name" }
        check(backup(ctx).renameTo(stateFile(ctx))) { "nothing to repair" }
        val anchor = anchorFile(ctx)
        val good = anchorBackup(ctx)
        check(if (good.exists()) good.renameTo(anchor) else !anchor.exists() || anchor.delete()) { "no good anchor" }
    }

    // revoke a client, or all, while a step of saving fails, every time. then, if `other`
    // is given, remember a denial for that client, which tries to save again. fails if the
    // change is reported as done.
    private fun unsavedRevocation(ctx: Context, change: String, id: String, other: String, fails: Step?): JSONObject {
        val faulty = FaultyStorage(ctx, { step, _ -> step == fails })
        val reported = try {
            when (change) {
                "revoke" -> TokenStore.revoke(faulty, id)
                "clear" -> TokenStore.clear(faulty)
                else -> throw IllegalArgumentException("unknown change: $change")
            }
            false
        } catch (_: Storage.NotSaved) {
            true
        }
        check(reported) { "reported as done" }
        check(TokenStore.list(ctx).none { it.id == id }) { "still in force" }
        if (other.isNotEmpty()) answer(faulty, other, ActionClass.LAUNCH, "other.app", false)
        return JSONObject()
    }

    // what a client may do about launching target while a change that gives it that access
    // is being saved (after each step), and afterwards. the step `fails` fails, if given.
    private fun offered(ctx: Context, change: String, id: String, target: String, fails: Step?): JSONObject {
        val decide = {
            // on a thread of its own, like another request: it hangs if the save has the lock.
            onOwnThread {
                Access.exclusive {
                    val mode = TokenStore.list(ctx).first { it.id == id }.mode
                    Permissions.decision(ctx, id, mode, ActionClass.LAUNCH, target).name
                }
            }
        }
        val during = JSONArray()
        val faulty = FaultyStorage(ctx, { step, _ -> step == fails }) { during.put(decide()) }
        try {
            when (change) {
                "allow_all" -> TokenStore.setMode(faulty, id, Defaults.MODE_ALLOW_ALL)
                "approve" -> answer(faulty, id, ActionClass.LAUNCH, target, true)
                "drop_denial" -> revokeGrants(faulty, id)
                else -> throw IllegalArgumentException("unknown change: $change")
            }
        } catch (_: Storage.NotSaved) {
            // counted in the failures below.
        }
        return JSONObject().put("during", during).put("after", decide())
            .put("unsaved", Storage.problem() != null).put("failures", Storage.failures().size)
            .put("warnings", faulty.warnings)
    }

    // the user denies what they approved a moment before, for `denied` (an app, or all of
    // them), after the step `during` of saving that approval. again: it could not be saved
    // at first, and is now being saved again.
    private fun overruled(
        ctx: Context, id: String, target: String, denied: String, again: Boolean, during: Step,
    ): JSONObject {
        var later: Permissions.Answer? = null
        val slow = FaultyStorage(ctx, { _, _ -> false }) { step ->
            if (later == null && step == during) later = Access.exclusive {
                Permissions.remember(ctx, id, ActionClass.LAUNCH, denied, false, { true })
            }
        }
        if (again) {
            answer(FaultyStorage(ctx, { step, _ -> step == Step.PREPARE }), id, ActionClass.LAUNCH, target, true)
            check(Storage.problem() == null && Storage.failures().size == 1) { "nothing to save again" }
            Storage.retry(slow)
        } else {
            answer(slow, id, ActionClass.LAUNCH, target, true)
        }
        Permissions.saveAnswer(ctx, checkNotNull(later) { "nothing was written" })
        check(Storage.failures().isEmpty()) { "the approval is still offered" }
        return JSONObject()
    }

    // set a client to allow-all, and deny it target just after the step `during` of saving
    // that; then save the denial. breaks: from the denial on, nothing can be prepared any
    // more. says whether each of the two was reported as done, and what the client may do
    // then.
    private fun deniedMeanwhile(ctx: Context, id: String, target: String, during: Step, breaks: Boolean): JSONObject {
        var denial: Permissions.Answer? = null
        val faulty = FaultyStorage(ctx, { step, _ -> breaks && denial != null && step == Step.PREPARE }) { step ->
            if (denial == null && step == during) denial = onOwnThread {
                Access.exclusive { Permissions.remember(ctx, id, ActionClass.LAUNCH, target, false, { true }) }
            }
        }
        val allowed = try {
            TokenStore.setMode(faulty, id, Defaults.MODE_ALLOW_ALL)
        } catch (_: Storage.NotSaved) {
            false
        }
        Permissions.saveAnswer(faulty, checkNotNull(denial) { "$during was not reached" })
        val mode = TokenStore.list(ctx).first { it.id == id }.mode
        return JSONObject().put("allowed", allowed).put("denied", Storage.problem() == null)
            .put("after", Permissions.decision(ctx, id, mode, ActionClass.LAUNCH, target).name)
    }

    // set a client to allow-all, and deny it target from another thread between the last check
    // of that change and the rename that makes it. "waited": the denial had to wait for the
    // rename, and was not in force before it. the rest is as for deniedMeanwhile.
    private fun deniedAtRename(ctx: Context, id: String, target: String, breaks: Boolean): JSONObject {
        val denying = FutureTask(Callable {
            Access.exclusive { Permissions.remember(ctx, id, ActionClass.LAUNCH, target, false, { true }) }
        })
        val thread = Thread(denying)
        var reached = false
        var waited = false
        val faulty = FaultyStorage(
            ctx,
            fails = { step, _ -> breaks && reached && step == Step.PREPARE },
            before = { step ->
                if (step == Step.LAND && !reached) {
                    reached = true
                    val held = Access.held()
                    thread.start()
                    // it either gets stuck at the lock, or gets through and ends.
                    val stopped = setOf(Thread.State.BLOCKED, Thread.State.TERMINATED)
                    val deadline = System.currentTimeMillis() + WAIT_S * 1000
                    while (thread.state !in stopped && System.currentTimeMillis() < deadline) Thread.sleep(1)
                    waited = held && thread.state == Thread.State.BLOCKED && Permissions.rules(ctx, id).isEmpty()
                }
            },
        )
        val allowed = try {
            TokenStore.setMode(faulty, id, Defaults.MODE_ALLOW_ALL)
        } catch (_: Storage.NotSaved) {
            false
        }
        check(reached) { "the rename was not reached" }
        Permissions.saveAnswer(faulty, denying.get(WAIT_S, TimeUnit.SECONDS))
        val mode = TokenStore.list(ctx).first { it.id == id }.mode
        return JSONObject().put("waited", waited)
            .put("allowed", allowed).put("denied", Storage.problem() == null)
            .put("after", Permissions.decision(ctx, id, mode, ActionClass.LAUNCH, target).name)
    }

    // "save again" at the very moment an approval turns out not to be saved, many times
    // over: the retry already waits for the disk when the step fails, so it goes on as soon
    // as the failed save lets go of it. "lost": approvals that are then neither in force
    // nor still listed as failed.
    private fun raceRetry(ctx: Context, id: String): JSONObject {
        var lost = 0
        repeat(RACES) { i ->
            val target = "race.app$i"
            var waited = false
            val retry = Thread { try { Storage.retry(ctx) } catch (_: Storage.NotSaved) {} }
            val faulty = FaultyStorage(ctx, { step, _ -> step == Step.PREPARE }) {
                retry.start()
                val deadline = System.currentTimeMillis() + WAIT_S * 1000
                while (retry.state != Thread.State.BLOCKED && System.currentTimeMillis() < deadline) Thread.sleep(1)
                waited = retry.state == Thread.State.BLOCKED
            }
            answer(faulty, id, ActionClass.LAUNCH, target, true)
            check(waited) { "the retry did not wait for the save" }
            retry.join(WAIT_S * 1000)
            val given = Permissions.rules(ctx, id).any { it.target == target }
            if (!given && Storage.failures().isEmpty()) lost++
        }
        return JSONObject().put("races", RACES).put("lost", lost)
            .put("given", Permissions.rules(ctx, id).size)
    }

    // set a client to allow-all, with a disk that does not answer until releaseSave. any
    // other save, also of the ui, then waits for this one.
    private fun blockSave(ctx: Context, id: String) {
        val blocked = CountDownLatch(1)
        val done = CountDownLatch(1)
        val slow = FaultyStorage(ctx, { _, _ -> false }) {
            blocked.countDown()
            done.await(BLOCK_MAX_S, TimeUnit.SECONDS)
        }
        unblock = done
        saver = Thread { TokenStore.setMode(slow, id, Defaults.MODE_ALLOW_ALL) }.also { it.start() }
        check(blocked.await(WAIT_S, TimeUnit.SECONDS)) { "nothing was written" }
    }

    // whether the save was blocked until now.
    private fun releaseSave(): Boolean {
        val thread = checkNotNull(saver) { "no save is blocked" }
        val blocked = thread.isAlive
        unblock?.countDown()
        thread.join(WAIT_S * 1000)
        check(!thread.isAlive) { "still saving" }
        saver = null
        return blocked
    }

    // take the authorization lock and keep it, so every request stops where it next
    // tries to act. release switches a surface off and on, or revokes a client (if one
    // is given), before letting go: the revocation then falls exactly between a
    // request's last step and its next.
    private fun hold() {
        val held = CountDownLatch(1)
        val done = CountDownLatch(1)
        released = done
        holder = Thread {
            Access.exclusive {
                held.countDown()
                if (done.await(HOLD_MAX_S, TimeUnit.SECONDS)) onRelease?.invoke()
            }
        }.also { it.start() }
        check(held.await(WAIT_S, TimeUnit.SECONDS)) { "could not take the lock" }
    }

    private fun release(ctx: Context, surface: String = "", client: String = "") {
        val thread = checkNotNull(holder) { "nothing is held" }
        check(thread.isAlive) { "the hold timed out" }
        onRelease = {
            if (surface.isNotEmpty()) offAndOn(ctx, surface)
            // only what is in memory: this runs with the lock held.
            if (client.isNotEmpty()) TokenStore.drop(ctx, client)
        }
        released?.countDown()
        thread.join(WAIT_S * 1000)
        check(!thread.isAlive) { "still holding the lock" }
        holder = null
        if (client.isNotEmpty()) TokenStore.revoke(ctx, client)  // now save it
    }

    // redeem a code on a permit that was valid when checked, and is revoked (or not)
    // before the redemption. this is the gap a request over the network can only hit
    // by luck.
    private fun latePair(ctx: Context, revoke: String, code: String): JSONObject {
        val generation = Access.Generation()
        val permit = checkNotNull(Access.Arrival(generation).permit(ctx, Surface.HTTP)) { "http is off" }
        permit.check()
        when (revoke) {
            "listener" -> generation.retire()
            "surface" -> offAndOn(ctx, "http")
            "none" -> {}
            else -> throw IllegalArgumentException("unknown revoke: $revoke")
        }
        val out = JSONObject()
        return try {
            val record = TokenStore.redeem(permit, ctx, code, System.currentTimeMillis(), "late")
            out.put("revoked", false).put("minted", record != null)
        } catch (_: Access.Revoked) {
            out.put("revoked", true).put("minted", false)
        }
    }

    // launch an app for a client whose token has been matched, and who is then revoked
    // (or not) before the command is admitted. the client is set to allow-all, so
    // nothing but its revocation can stop the command.
    private fun lateRun(ctx: Context, id: String, revoke: Boolean, pkg: String): JSONObject {
        check(TokenStore.setMode(ctx, id, Defaults.MODE_ALLOW_ALL)) { "no such client" }
        val record = TokenStore.list(ctx).first { it.id == id }
        val permit = checkNotNull(Access.Arrival().permit(ctx, Surface.HTTP)) { "http is off" }.forClient(ctx, record)
        permit.check()
        if (revoke) TokenStore.revoke(ctx, id)
        val get = { k: String -> if (k == Extras.PACKAGE) pkg else null }
        val out = JSONObject()
        return try {
            val result = Commands.runGuarded(ctx, Cmd.LAUNCH, get, record, SystemClock.uptimeMillis() + APPROVAL_MS, permit)
            out.put("revoked", false).put("ran", result.ok)
        } catch (_: Access.Revoked) {
            out.put("revoked", true).put("ran", false)
        }
    }

    // leave the app in front, and wait until android says so.
    private fun goHome() {
        val service = checkNotNull(MimicService.instance) { "the service is off" }
        val before = service.front()
        check(service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)) { "could not go home" }
        val deadline = System.currentTimeMillis() + WAIT_S * 1000
        while (service.front() == before) {
            check(System.currentTimeMillis() < deadline) { "still in front" }
            Thread.sleep(SETTLE_MS)
        }
    }

    // run a command on the screen, and change something after the command was admitted: its
    // preview and preflight can also read arguments, so wait for the execution guard.
    private fun late(ctx: Context, command: String, id: String, change: () -> Unit): JSONObject {
        val record = TokenStore.list(ctx).first { it.id == id }
        val permit = checkNotNull(Access.Arrival().permit(ctx, Surface.HTTP)) { "http is off" }.forClient(ctx, record)
        var admitted = false
        val get = { k: String ->
            if (!admitted && Sessions.executing()) {
                admitted = true
                change()
            }
            when (k) {
                Extras.X, Extras.Y -> "10"
                Extras.DIRECTION -> "down"
                Extras.NAV -> "back"
                else -> null
            }
        }
        val result = Commands.runGuarded(ctx, command, get, record, SystemClock.uptimeMillis() + APPROVAL_MS, permit)
        return JSONObject().put("admitted", admitted).put("ok", result.ok).put("error", result.error ?: "")
    }

    // another request's prompt is to come up when a tap has been checked and not dispatched
    // yet. "waited": it was held up until then, and nothing was shown. "performed": the tap
    // went through. "after": what a tap hears once the prompt is up.
    private fun gestureMeetsPrompt(): JSONObject {
        val service = checkNotNull(MimicService.instance) { "the service is off" }
        val app = service.front()
        val prompt = Thread { ask(service, app, 2 * WAIT_S * 1000) }
        var waited = false
        try {
            val performed = service.swipe(app, 10, 10, 10, 10, Defaults.TAP_DURATION_MS) {
                if (prompt.state == Thread.State.NEW) {
                    prompt.start()
                    // it gets stuck at the lock, or else is up, and waits for an answer.
                    until { prompt.state == Thread.State.TIMED_WAITING || service.promptUp() }
                    waited = prompt.state == Thread.State.TIMED_WAITING && !service.promptUp()
                }
            }
            check(until { service.promptUp() }) { "the prompt never came up" }
            val after = try {
                service.tap(app, 10, 10, Defaults.TAP_DURATION_MS).toString()
            } catch (e: Blocklist.Refused) {
                e.message
            }
            return JSONObject().put("waited", waited).put("performed", performed).put("after", after)
        } finally {
            takeDown(service, prompt)
        }
    }

    // ask for approval as Commands.ask does, giving up after ms. what the client would hear if
    // the user was not asked, else nothing.
    private fun ask(service: MimicService, app: String, ms: Long): String {
        val by = SystemClock.uptimeMillis() + ms
        try {
            if (!service.takePromptTurn(by)) return Blocklist.BUSY_ERROR
            try {
                service.promptPermission("race", "race", ActionClass.READ, app, null, by)
            } finally {
                service.endPromptTurn()
            }
        } catch (_: InterruptedException) {
            // see takeDown.
        } catch (e: Blocklist.Refused) {
            return e.message ?: ""
        }
        return ""
    }

    private fun takeDown(service: MimicService, prompt: Thread) {
        prompt.interrupt()
        prompt.join(WAIT_S * 1000)
        until { !service.promptUp() }
    }

    // a prompt is to come up during a gesture that lasts ms, whose request may be interrupted
    // meanwhile, as a revocation does. "early": the prompt was up before the gesture could
    // have ended. "performed": the gesture went through. "kept": its thread is still
    // interrupted afterwards, so that its request stops.
    private fun gestureRunsOn(ms: Long, interrupt: Boolean): JSONObject {
        val service = checkNotNull(MimicService.instance) { "the service is off" }
        val app = service.front()
        val checked = AtomicLong()  // just before it is dispatched
        val kept = AtomicBoolean()
        val gesture = FutureTask(Callable {
            service.swipe(app, 10, 10, 10, 10, ms) { checked.set(SystemClock.uptimeMillis()) }
                .also { kept.set(Thread.interrupted()) }
        })
        val thread = Thread(gesture).also { it.start() }
        val prompt = Thread { ask(service, app, ms + 2 * WAIT_S * 1000) }
        try {
            check(until { checked.get() != 0L }) { "the gesture was not dispatched" }
            Thread.sleep(SETTLE_MS)
            prompt.start()
            if (interrupt) thread.interrupt()
            check(until(ms + WAIT_S * 1000) { service.promptUp() }) { "the prompt never came up" }
            val early = SystemClock.uptimeMillis() < checked.get() + ms
            val performed = gesture.get(ms + WAIT_S * 1000, TimeUnit.MILLISECONDS)
            return JSONObject().put("performed", performed).put("kept", kept.get()).put("early", early)
        } finally {
            takeDown(service, prompt)
        }
    }

    // whether the session controls may change now. what it says has to be what it did.
    private fun reshapes(service: MimicService): Boolean {
        var changed = false
        val said = service.betweenGestures { changed = true }
        check(said == changed) { "said $said, did $changed" }
        return changed
    }

    // android's word that a tap has ended comes only long after it should have, since the main
    // thread, which it comes on, is busy. "performed": what the tap reports then. "refused":
    // what a request for approval hears meanwhile. "reshaped": whether the session controls could
    // change meanwhile, and "reshaped_after": once it has ended. "asked": the user is asked
    // again afterwards.
    private fun gestureUnreported(): JSONObject {
        val service = checkNotNull(MimicService.instance) { "the service is off" }
        val app = service.front()
        val busy = CountDownLatch(1)
        val done = CountDownLatch(1)
        val prompt = Thread { ask(service, app, 2 * WAIT_S * 1000) }
        try {
            val performed = service.swipe(app, 10, 10, 10, 10, Defaults.TAP_DURATION_MS) {
                if (busy.count > 0) {
                    Handler(Looper.getMainLooper()).post {
                        busy.countDown()
                        done.await(MAIN_BUSY_MAX_MS, TimeUnit.MILLISECONDS)
                    }
                    check(busy.await(WAIT_S, TimeUnit.SECONDS)) { "the main thread did not answer" }
                }
            }
            val refused = ask(service, app, 2 * WAIT_S * 1000)
            val reshaped = reshapes(service)
            done.countDown()
            check(until { !service.gestureUnended() }) { "the gesture never ended" }
            // the controls themselves may have the turn for a moment.
            val after = until { reshapes(service) }
            prompt.start()
            return JSONObject().put("performed", performed).put("refused", refused)
                .put("reshaped", reshaped).put("reshaped_after", after)
                .put("asked", until { service.promptUp() })
        } finally {
            done.countDown()
            takeDown(service, prompt)
        }
    }

    // android takes the drag of a scroll, and then refuses the hold that lifts the finger.
    // "performed": what the scroll reports. "refused": what a request for approval hears then.
    // "kept": the scroll still counts as unended after that. "reshaped": whether the session
    // controls could change then. "tapped": a later gesture goes through. "asked": after that
    // one, the user is asked again.
    private fun scrollNotLifted(): JSONObject {
        val service = checkNotNull(MimicService.instance) { "the service is off" }
        val app = service.front()
        val prompt = Thread { ask(service, app, 2 * WAIT_S * 1000) }
        try {
            val performed = service.scroll(app, "down", Defaults.SCROLL_DURATION_MS) { _, _ -> false }
            val refused = ask(service, app, 2 * WAIT_S * 1000)
            val kept = service.gestureUnended()
            val reshaped = reshapes(service)
            val tapped = service.tap(app, 10, 10, Defaults.TAP_DURATION_MS)
            prompt.start()
            return JSONObject().put("performed", performed).put("refused", refused).put("kept", kept)
                .put("reshaped", reshaped).put("tapped", tapped).put("asked", until { service.promptUp() })
        } finally {
            takeDown(service, prompt)
        }
    }

    // a command, with its default duration, whose gestures have to have ended in `left` ms.
    private fun gestureInTime(ctx: Context, command: String, left: Long): JSONObject {
        val app = checkNotNull(MimicService.instance) { "the service is off" }.front()
        val args = mapOf(
            Extras.X to "10", Extras.Y to "10", Extras.X2 to "10", Extras.Y2 to "10", Extras.DIRECTION to "down",
        )
        val result = Commands.run(ctx, command, { args[it] }, app, SystemClock.uptimeMillis() + left)
        return JSONObject().put("ok", result.ok).put("error", result.error ?: "")
    }

    // the app is left when a tap in it has been checked and not dispatched yet.
    private fun gestureMeetsHome(): JSONObject {
        val service = checkNotNull(MimicService.instance) { "the service is off" }
        var left = false
        val result = try {
            service.swipe(service.front(), 10, 10, 10, 10, Defaults.TAP_DURATION_MS) {
                if (!left) {
                    left = true
                    goHome()
                }
            }.toString()
        } catch (e: Blocklist.Refused) {
            e.message
        }
        return JSONObject().put("left", left).put("result", result)
    }

    // whether it came true in time.
    private fun until(ms: Long = WAIT_S * 1000, done: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + ms
        while (!done()) {
            if (System.currentTimeMillis() >= deadline) return false
            Thread.sleep(1)
        }
        return true
    }

    // A detached editable always fails closed. Use a classless, non-editable
    // node to isolate Android password flags in output, search and typing.
    @Suppress("DEPRECATION")
    private fun redacted(type: Int, password: Boolean, editable: Boolean): JSONObject {
        val node = AccessibilityNodeInfo.obtain()
        if (editable) node.className = "android.widget.EditText"
        node.text = "hunter2"
        node.contentDescription = "hunter2"
        node.inputType = type
        node.isPassword = password
        node.isEditable = editable
        node.isVisibleToUser = true
        val config = { args: Map<String, String> -> ViewConfig.from { args[it] } }
        val fields = NODE_FIELDS.joinToString(",")
        val outputs = listOf("tree", "flat", "compact")
            .map { NodeTree.render(node, config(mapOf(Extras.FORMAT to it, Extras.FIELDS to fields))).toString() }
        val found = listOf("text", "desc")
            .count { NodeTree.firstMatch(node, config(mapOf(Extras.BY to it, Extras.QUERY to "hunter"))) != null }
        val service = checkNotNull(MimicService.instance) { "the service is off" }
        // a made up node cannot be refreshed, so typing into it is always refused: but only as
        // a password field if it is one.
        val typed = try { service.setNodeText(service.front(), node, "x").toString() } catch (e: RuntimeException) { e.message }
        // Fabricated nodes have no accessibility connection. Supply only
        // the topology here, reading both siblings through the real adapter.
        fun attached(label: String): Boolean {
            val sibling = AccessibilityNodeInfo.obtain().apply { text = label }
            val info = listOf(FieldInfo(count = 2), NodeTree.fieldInfo(sibling, false), NodeTree.fieldInfo(node, false))
            return PasswordMask(object : PasswordNodes<Int> {
                override fun read(node: Int) = info[node]
                override fun childList(node: Int) = if (node == 0) listOf(1, 2) else emptyList()
                override fun parent(node: Int) = if (node == 0) null else 0
                override fun label(node: Int): Int? = null
            }).standalone(2)
        }
        return JSONObject().put("outputs", JSONArray(outputs)).put("found", found).put("typed", typed)
            .put("shows", NodeTree.showsSecret(node))
            .put("neutral", attached("Usuario")).put("spanish", attached("Contraseña"))
    }

    // pair, then send the answer the way the server does, over a socket of our own,
    // with a revocation right before the response-admission point, or right after it
    // and before the first byte is written. says how sending ended, and whether the
    // token reached the other end.
    private fun lateAnswer(ctx: Context, revoke: String, at: String, code: String): JSONObject {
        check(at == "before" || at == "after") { "unknown point: $at" }
        val generation = Access.Generation()
        val permit = checkNotNull(Access.Arrival(generation).permit(ctx, Surface.HTTP)) { "http is off" }
        val record = checkNotNull(TokenStore.redeem(permit, ctx, code, System.currentTimeMillis(), "late")) { "bad code" }
        // on a thread of its own, as from the ui: it hangs here if sending holds the lock.
        val strike = {
            onOwnThread {
                when (revoke) {
                    "client" -> TokenStore.revoke(ctx, record.id)
                    "listener" -> generation.retire()
                    "surface" -> offAndOn(ctx, "http")
                    "none" -> {}
                    else -> throw IllegalArgumentException("unknown revoke: $revoke")
                }
            }
        }
        return ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            Socket(server.inetAddress, server.localPort).use { peer ->
                peer.soTimeout = (WAIT_S * 1000).toInt()
                val client = Tapped(server.accept()) { if (at == "after") strike() }
                val outcome = client.use {
                    if (at == "before") strike()
                    try {
                        HostService.respondBytes(it, "200 OK", record.token.toByteArray(Charsets.UTF_8),
                            "text/plain", permit.forClient(ctx, record))
                        "sent"
                    } catch (_: Access.Revoked) {
                        "refused"
                    } catch (_: IOException) {
                        "cancelled"
                    }
                }
                val received = String(peer.getInputStream().readBytes(), Charsets.UTF_8)
                JSONObject().put("outcome", outcome).put("delivered", record.token in received)
            }
        }
    }

    // a socket that runs beforeWrite when it is asked for its output, which the server
    // does once the response is admitted.
    private class Tapped(private val real: Socket, private val beforeWrite: () -> Unit) : Socket() {
        override fun getOutputStream(): OutputStream {
            beforeWrite()
            return real.getOutputStream()
        }

        override fun close() = real.close()
    }

    // Interleave after preparation but before the locked check and rename.
    private fun racePair(ctx: Context, during: String): JSONObject {
        val victim = mint(ctx, "victim")
        val code = startPairing(ctx, System.currentTimeMillis())
        val permit = checkNotNull(Access.Arrival().permit(ctx, Surface.HTTP))
        var reached = false
        var newer: String? = null
        val disk = FaultyStorage(ctx, { _, _ -> false }, then = { step ->
            if (step == Step.PREPARE && !reached) {
                reached = true
                when (during) {
                    "client" -> check(TokenStore.drop(ctx, victim.id))
                    "surface" -> offAndOn(ctx, "mcp")
                    "new" -> newer = startPairing(ctx, System.currentTimeMillis())
                    else -> error("unknown transition")
                }
            }
        })
        val paired = try {
            TokenStore.redeem(permit, disk, code, System.currentTimeMillis(), "racer")
        } catch (_: Access.Revoked) { null }
        check(reached)
        val next = newer?.let { TokenStore.redeem(permit, ctx, it, System.currentTimeMillis(), "next") }
        val result = JSONObject().put("paired", paired != null).put("newer", next != null)
            .put("victim", TokenStore.verify(ctx, victim.token))
            .put("failures", Storage.failures().size)
        TokenStore.revoke(ctx, victim.id)
        for (r in listOfNotNull(paired, next)) TokenStore.revoke(ctx, r.id)
        return result
    }

    // the same without luck: for each kind of change to the token list, whether it
    // waits while someone else has the lock, and takes effect once they let go.
    private fun lockedChanges(ctx: Context): JSONObject {
        val original = TokenStore.list(ctx).map { it.id }
        val client = mint(ctx, "locked")
        val changes = listOf<Pair<String, () -> Any>>(
            "mint" to { mint(ctx, "locked") },
            "mode" to { TokenStore.setMode(ctx, client.id, Defaults.MODE_ALLOW_ALL) },
            "revoke" to { TokenStore.revoke(ctx, client.id) },
        )
        val out = JSONObject()
        for ((name, change) in changes) {
            hold()
            val before = TokenStore.list(ctx)
            val thread = Thread { change() }.also { it.start() }
            thread.join(SETTLE_MS)
            val waited = thread.isAlive && TokenStore.list(ctx) == before
            release(ctx)
            thread.join(WAIT_S * 1000)
            out.put(name, waited && TokenStore.list(ctx) != before)
        }
        for (r in TokenStore.list(ctx)) if (r.id !in original) TokenStore.revoke(ctx, r.id)
        return out
    }

    private fun <T> onOwnThread(block: () -> T): T {
        val task = FutureTask(Callable { block() })
        Thread(task).start()
        return task.get(WAIT_S, TimeUnit.SECONDS)
    }

    // a manifest receiver is a new object for each broadcast; the state is not.
    private companion object {
        const val HOUR_MS = 60 * 60_000L
        const val DAY_MS = 24 * HOUR_MS
        const val HOLD_MAX_S = 30L
        const val BLOCK_MAX_S = 180L  // the suite goes through the ui meanwhile, which is slow
        const val WAIT_S = 5L
        const val SETTLE_MS = 300L
        const val RUNS_OUT_MS = 2_000L
        // longer than a tap and Defaults.GESTURE_MARGIN_MS, shorter than what android puts up with.
        const val MAIN_BUSY_MAX_MS = 4_500L
        const val RACES = 50
        const val AUDIT_SHOWN = 40  // few enough for the result of a broadcast
        const val APPROVAL_MS = 25_000L  // the prompt has to be found and answered in that time

        // the preference file of AppState.
        const val SWITCHES = "state"

        // neither json nor anything else that is ever in that file.
        const val BROKEN = "broken-journal"

        // the preference files of the old format.
        const val OLD_CLIENTS = "auth"
        const val OLD_RULES = "perms"
        val OLD = listOf(OLD_CLIENTS, OLD_RULES)

        @Volatile var holder: Thread? = null
        @Volatile var released: CountDownLatch? = null
        @Volatile var onRelease: (() -> Unit)? = null
        @Volatile var saver: Thread? = null
        @Volatile var unblock: CountDownLatch? = null
    }
}
