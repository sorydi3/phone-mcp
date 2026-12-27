package com.khimaros.mimic

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
        "race_pair" -> racePair(ctx)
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
        "redacted" -> redacted(get("type").toInt(), get("password") == "true")
        else -> throw IllegalArgumentException("unknown op: $op")
    }

    private fun set(ctx: Context, surface: String, value: Boolean) = when (surface) {
        "intents" -> AppState.setIntents(ctx, value)
        "http" -> AppState.setHttp(ctx, value)
        "mcp" -> AppState.setMcp(ctx, value)
        else -> throw IllegalArgumentException("unknown surface: $surface")
    }

    private fun offAndOn(ctx: Context, surface: String) {
        set(ctx, surface, false)
        set(ctx, surface, true)
    }

    // give the approval pref (AppState's PREFS and KEY_APPROVAL) the wrong type, so
    // that reading it throws a ClassCastException, as SharedPreferences documents: an
    // error no handler expects. false removes it, which is back to the default, on.
    private fun breakApproval(ctx: Context, broken: Boolean) {
        val edit = ctx.getSharedPreferences("state", Context.MODE_PRIVATE).edit()
        if (broken) edit.putString("require_approval", "broken") else edit.remove("require_approval")
        edit.apply()
    }

    // remember an answer, as Commands.ask does.
    private fun answer(ctx: Context, id: String, cls: String, target: String, allow: Boolean) =
        Permissions.saveAnswer(ctx, Access.exclusive { Permissions.remember(ctx, id, cls, target, allow) })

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
            Access.exclusive { Permissions.remember(ctx, id, ActionClass.LAUNCH, target, allow) { draws.next() } }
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
                val code = TokenStore.startPairing(now)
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

    // the app can still read its file, but not replace it, also after a restart.
    private fun breakStorage(ctx: Context, broken: Boolean) =
        check(ctx.filesDir.setWritable(!broken)) { "could not change the files directory" }

    // put what is in force where, and as, it was kept before there was a StateFile, and keep
    // a good copy of that file for repair. beside: leave the file itself too. the app does not
    // notice until it is restarted.
    private fun oldFormat(ctx: Context, how: String, beside: Boolean) {
        val file = stateFile(ctx)
        file.copyTo(backup(ctx), overwrite = true)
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
        if (!beside) check(file.delete()) { "there was no file" }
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
    // there too: they must not be used instead.
    private fun damage(ctx: Context, how: String) {
        val file = stateFile(ctx)
        file.copyTo(backup(ctx), overwrite = true)
        writeOld(ctx)
        val content = file.readBytes()
        val text = String(content, Charsets.UTF_8)
        file.writeBytes(when (how) {
            "empty" -> ByteArray(0)
            "cut" -> content.copyOf(content.size / 2)
            // still json, and still a list of clients: only the hash tells.
            "changed" -> text.replaceFirst("\"kind\":\"legacy\"", "\"kind\":\"paired\"")
                .also { check(it != text) { "nothing to change" } }.toByteArray(Charsets.UTF_8)
            "same_id", "same_subject", "same_client" -> ambiguous(text, how)
            else -> throw IllegalArgumentException("unknown damage: $how")
        })
    }

    // the same content and a hash that is right, but with one more rule, the opposite of one
    // that is there, which has the id of that rule or is about the same thing; or with one
    // more client, which has the id of another.
    private fun ambiguous(text: String, how: String): ByteArray {
        val all = JSONObject(text.substringAfter('\n'))
        if (how == "same_client") {
            val clients = all.getJSONArray("clients")
            clients.put(JSONObject(clients.getJSONObject(0).toString()).put("t", "other"))
        } else {
            val rules = all.getJSONObject("rules")
            val list = rules.getJSONArray(rules.keys().next())
            val rule = list.getJSONObject(0)
            val other = JSONObject(rule.toString()).put("allow", !rule.getBoolean("allow"))
            list.put(if (how == "same_id") other.put("target", "other.app") else other.put("id", "other"))
        }
        val json = all.toString()
        val hash = MessageDigest.getInstance("SHA-256").digest(json.toByteArray(Charsets.UTF_8))
        return (hash.joinToString("") { "%02x".format(it) } + "\n" + json).toByteArray(Charsets.UTF_8)
    }

    // put the good copy back, without files in the old format, which the app would leave there.
    private fun repair(ctx: Context) {
        for (name in OLD) check(ctx.deleteSharedPreferences(name)) { "could not delete $name" }
        check(backup(ctx).renameTo(stateFile(ctx))) { "nothing to repair" }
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
                Permissions.remember(ctx, id, ActionClass.LAUNCH, denied, false)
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
                Access.exclusive { Permissions.remember(ctx, id, ActionClass.LAUNCH, target, false) }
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
            Access.exclusive { Permissions.remember(ctx, id, ActionClass.LAUNCH, target, false) }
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
            val result = Commands.runGuarded(ctx, Cmd.LAUNCH, get, record, 0, permit)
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
    // arguments are first read then. "admitted": whether it got that far.
    private fun late(ctx: Context, command: String, id: String, change: () -> Unit): JSONObject {
        val record = TokenStore.list(ctx).first { it.id == id }
        val permit = checkNotNull(Access.Arrival().permit(ctx, Surface.HTTP)) { "http is off" }.forClient(ctx, record)
        var admitted = false
        val get = { k: String ->
            if (!admitted) {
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
        val result = Commands.runGuarded(ctx, command, get, record, 0, permit)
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

    // android's word that a tap has ended comes only long after it should have, since the main
    // thread, which it comes on, is busy. "performed": what the tap reports then. "refused":
    // what a request for approval hears meanwhile. "asked": the user is asked again afterwards.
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
            done.countDown()
            check(until { !service.gestureUnended() }) { "the gesture never ended" }
            prompt.start()
            return JSONObject().put("performed", performed).put("refused", refused)
                .put("asked", until { service.promptUp() })
        } finally {
            done.countDown()
            takeDown(service, prompt)
        }
    }

    // android takes the drag of a scroll, and then refuses the hold that lifts the finger.
    // "performed": what the scroll reports. "refused": what a request for approval hears then.
    // "kept": the scroll still counts as unended after that. "tapped": a later gesture goes
    // through. "asked": after that one, the user is asked again.
    private fun scrollNotLifted(): JSONObject {
        val service = checkNotNull(MimicService.instance) { "the service is off" }
        val app = service.front()
        val prompt = Thread { ask(service, app, 2 * WAIT_S * 1000) }
        try {
            val performed = service.scroll(app, "down", Defaults.SCROLL_DURATION_MS) { _, _ -> false }
            val refused = ask(service, app, 2 * WAIT_S * 1000)
            val kept = service.gestureUnended()
            val tapped = service.tap(app, 10, 10, Defaults.TAP_DURATION_MS)
            prompt.start()
            return JSONObject().put("performed", performed).put("refused", refused).put("kept", kept)
                .put("tapped", tapped).put("asked", until { service.promptUp() })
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

    // a field of an input type, with a secret in it, as every output has it, whether queries
    // can find the secret, and what typing into it does. the field is made up here: android
    // lets an app fill in a node, and no screen of another app is sure to have such a field.
    @Suppress("DEPRECATION")  // the constructor needs a newer android
    private fun redacted(type: Int, password: Boolean): JSONObject {
        val node = AccessibilityNodeInfo.obtain()
        node.className = "android.widget.EditText"
        node.text = "hunter2"
        node.contentDescription = "hunter2"
        node.inputType = type
        node.isPassword = password
        node.isEditable = true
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
        return JSONObject().put("outputs", JSONArray(outputs)).put("found", found).put("typed", typed)
            .put("shows", NodeTree.showsSecret(node))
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

    // revoke one client while another pairs, many times over. "back": revoked clients
    // that are valid again; "lost": paired clients that are not.
    private fun racePair(ctx: Context): JSONObject {
        var back = 0
        var lost = 0
        repeat(RACES) {
            val victim = mint(ctx, "victim")
            val code = TokenStore.startPairing(System.currentTimeMillis())
            val permit = checkNotNull(Access.Arrival().permit(ctx, Surface.HTTP)) { "http is off" }
            val start = CyclicBarrier(2)
            val pairing = FutureTask(Callable {
                start.await()
                TokenStore.redeem(permit, ctx, code, System.currentTimeMillis(), "racer")
            })
            Thread(pairing).start()
            start.await()
            TokenStore.revoke(ctx, victim.id)
            val paired = checkNotNull(pairing.get(WAIT_S, TimeUnit.SECONDS)) { "did not pair" }
            if (TokenStore.verify(ctx, victim.token)) back++
            if (!TokenStore.verify(ctx, paired.token)) lost++
            TokenStore.revoke(ctx, paired.id)
        }
        return JSONObject().put("races", RACES).put("back", back).put("lost", lost)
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
        const val HOLD_MAX_S = 30L
        const val BLOCK_MAX_S = 180L  // the suite goes through the ui meanwhile, which is slow
        const val WAIT_S = 5L
        const val SETTLE_MS = 300L
        // longer than a tap and Defaults.GESTURE_MARGIN_MS, shorter than what android puts up with.
        const val MAIN_BUSY_MAX_MS = 4_500L
        const val RACES = 50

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
