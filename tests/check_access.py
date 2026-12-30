#!/usr/bin/env python3
"""static checks on authorization guarantees, for hosts without a device: a change to who
may do what is on disk before it is reported as done, a launch starts only the app it was
authorized for, a command on the screen acts only on the app it was authorized for, blocked
apps are out of reach, passwords are masked, what is decided is logged before it counts, and
no client can take up all of the server. they read the source, so they show how it
is written and not that it works: the device tests are test_revocation_survives_a_crash and
those after it in test_e2e.py. in particular they cannot prove anything about crashes, or about
what happens at the same time."""

import os
import pathlib
import re
import shutil
import subprocess
import tempfile
import unittest

SRC = pathlib.Path(__file__).resolve().parents[1] / "app/src/main/kotlin/com/khimaros/mimic"


def source(name):
    """a kotlin file without its comments."""
    text = (SRC / name).read_text(encoding="utf-8")
    return re.sub(r"(?m)(^|\s)//.*$", "", text)


def body(text, name):
    """a member function of a top-level object or class, from its name to its end."""
    m = re.search(rf"(?ms)^    [\w ]*\bfun (?:<[^>]*> )?{name}\(.*?(?=^    \}}$|^$)", text)
    assert m, f"no function {name}"
    return m.group(0)


class SessionTest(unittest.TestCase):
    def test_scope_and_receipt(self):
        if not (shutil.which("kotlinc") and shutil.which("java")):
            if os.environ.get("CI"):
                self.fail("CI requires kotlinc and java for session fixtures")
            self.skipTest("requires kotlinc and java")
        with tempfile.TemporaryDirectory() as tmp:
            jar = pathlib.Path(tmp) / "session.jar"
            fixture = pathlib.Path(__file__).with_name("SessionPolicyTest.kt")
            subprocess.run(["kotlinc", SRC / "Protocol.kt", SRC / "SessionPolicy.kt", SRC / "WindowPolicy.kt",
                            SRC / "Sessions.kt", SRC / "AuditRefresh.kt",
                            *sorted(fixture.with_name("session_stubs").glob("*.kt")), fixture,
                            "-include-runtime", "-d", jar], check=True)
            subprocess.run(["java", "-jar", jar], check=True)

    def test_pause_stop_and_kill(self):
        sessions = source("Sessions.kt")
        self.assertIn("state.invalidate()", body(sessions, "invalidate"))
        self.assertNotRegex(sessions, r"state\.(epoch|paused)\s*=(?!=)")
        self.assertIn("Sessions.pause()", source("KeepAwake.kt"))
        self.assertIn("Sessions.kill()", source("AppState.kt"))
        self.assertIn("Sessions.invalidate()", body(source("Access.kt"), "trustChanged"))
        self.assertIn("Permissions.beginStop(", body(sessions, "stop"))
        self.assertIn("state.epoch === epoch", body(sessions, "save"))
        self.assertIn("Sessions.checkExecution()", body(source("MimicService.kt"), "allowedRoots"))
        self.assertIn("Sessions.checkExecution()", body(source("MimicService.kt"), "dispatchSync"))
        self.assertNotIn("performGlobalAction", source("Sessions.kt"))

    def test_delivery_after_capture_and_back_dispatch(self):
        guarded = source("Commands.kt").split("fun runGuarded(", 1)[1]
        for kind in ("READ", "SCREENSHOT", "PACKAGES"):
            self.assertIn("ActionClass." + kind, guarded.split("val result = if (launch", 1)[1].split("permit.guardResponse")[0])
        self.assertRegex(guarded, r"if \(!stillAllowed\(\)\) return@guarded fail.*\s+permit.guardResponse \{\s+permit.sessionCurrent\(\) && !Sessions.paused\(\) && Sessions.owns")
        self.assertIn("Sessions.checkExecution()\n        return performGlobalAction(action)", body(source("MimicService.kt"), "globalNav"))

    def test_talkback_controls_and_bounds(self):
        controls = source("SessionControls.kt")
        service = source("MimicService.kt")
        for piece in ("indicator(window)", "TYPE_INPUT_METHOD", "policy.underlying(shown)"):
            self.assertIn(piece, body(service, "appRoot"))
        for piece in ("host.resumeSession()", "Sessions.pause()", "Sessions.stop(host, it.client)",
                      "AppState.setAllSurfaces(host, false)", "front == displayed?.app", "GLOBAL_ACTION_BACK",
                      "contentDescription", "getLocationOnScreen", "settled()?.let { Rect.intersects(it, path) }", "min left",
                      "setBackgroundColor(0xff982433", "if (state != null) schedule(state)"):
            self.assertIn(piece, controls)
        # turning everything off belongs in the first expanded row, not in extra.
        self.assertIn('button("Turn off", "Turn off all access for every assistant") {', controls)
        self.assertEqual(re.findall(r'button\("(\w+)", "[^"]*", extra\)', controls), ["Back"])
        # it says what was done, and not only of what class it was.
        self.assertIn("· ${state.action}\\n", controls)
        self.assertIn("SessionPolicy.actionName(it.lastAction)", body(source("Sessions.kt"), "badge"))
        self.assertIn("controls.overlaps(touched)", body(service, "requireGesture"))
        self.assertNotIn("heightPixels / 4", service)
        # the e2e hook refuses titles it does not know, so it has to know every button.
        hooks = (SRC.parents[4] / "debug/kotlin/com/khimaros/mimic/TestHooks.kt").read_text(encoding="utf-8")
        known = re.search(r"check\(title in setOf\((.*?)\)\)", hooks).group(1)
        titles = re.findall(r'\bbutton\("([^"]+)"', controls)
        self.assertEqual(len(titles), 5)
        for title in titles:
            self.assertIn(f'"{title}"', known)
        # an approval starts at who is asking, not at the details or a button.
        prompt = body(service, "showPrompt")
        self.assertRegex(prompt, r"findViewById<TextView>\(R\.id\.prompt_text\)\.apply \{[^}]*requestFocus\(\)")
        self.assertEqual(prompt.count("requestFocus()"), 1)

    def test_controls_keep_still_during_a_gesture(self):
        controls, service = source("SessionControls.kt"), source("MimicService.kt")
        # what can resize them is done between gestures, and the next gesture waits for the layout.
        reshape = body(controls, "reshape")
        for piece in ("host.betweenGestures {", "unsettle()", "change()", "window.requestLayout()"):
            self.assertIn(piece, reshape)
        self.assertLess(reshape.index("unsettle()"), reshape.index("change()"))
        self.assertIn("if (!reshape { extra.visibility = ", body(controls, "toggleExtra"))
        self.assertIn("if (!shown) draw() else if (!reshape(draw)) {", controls)
        self.assertEqual(controls.count("label.text = "), 1)
        self.assertEqual(controls.count("extra.visibility = "), 3)  # toggleExtra, expand and hide
        hide = body(controls, "hide")
        self.assertLess(hide.index("if (window.parent != null) return"), hide.index("laidOut(null)"))
        self.assertLess(hide.index("laidOut(null)"), hide.index("extra.visibility"))
        self.assertIn("settling?.await(", body(controls, "settled"))
        # nor does a gesture go by a list of windows that leaves them out.
        gesture = body(service, "requireGesture")
        self.assertIn("snapshot.any { it.controls && Rect.intersects(it.bounds, touched) }", gesture)
        self.assertIn("val snapshot = all.map { seen(it) }", gesture)
        self.assertIn("policy.permits(window.input, window.bounds, touched)", gesture)
        self.assertIn("return snapshot", gesture)
        self.assertIn("windowPolicy().input(target,", body(service, "requireFresh"))
        self.assertIn("WindowPolicy.Input.KNOWN -> Unit", body(service, "requireFresh"))
        self.assertIn("if (!reshape {", body(controls, "expand"))
        self.assertIn("handler.postDelayed(collapse", body(controls, "expand"))
        self.assertIn("TYPE_INPUT_METHOD", body(controls, "run"))
        self.assertIn("if (touchWindows().map { seen(it) } == before) return", body(service, "requireSteady"))
        self.assertIn("isControls(it) || !indicator(it)", body(service, "touchWindows"))
        # a scroll stays below them, and they cannot grow after it has looked where they end.
        scroll = body(service, "scroll")
        steps = [scroll.index(s) for s in ("return withScreen(", "controls.bottom()", "dragHold(")]
        self.assertEqual(steps, sorted(steps))

    def test_scroll_with_a_query_discloses_the_screen(self):
        self.assertIn("SessionPolicy.shares(cls, preview?.readsScreen == true)", body(source("MimicService.kt"), "showPrompt"))
        self.assertIn("Sessions.admit(attempt, target, cls, action, preview.readsScreen)", source("Commands.kt"))
        self.assertIn("receipt.record(app, cls, action, readsScreen)", body(source("Sessions.kt"), "admit"))

    def test_stop_and_client_isolation(self):
        stop = body(source("Permissions.kt"), "beginStop")
        self.assertIn("rules.filterNot { it.allow }", stop)
        self.assertIn("Defaults.MODE_ASK", stop)
        self.assertNotIn("Storage.offer", stop)
        sessions = source("Sessions.kt")
        self.assertNotIn("finish()", body(sessions, "pending"))
        self.assertIn("it.client == id", body(sessions, "pending"))
        self.assertIn("Permissions.beginStop(ctx.applicationContext, id)", body(sessions, "stop"))
        commands = source("Commands.kt")
        self.assertIn("scope?.client == record.id && target != scope.app", commands)
        self.assertLess(commands.index("val command = {"), commands.index("Sessions.admit("))
        self.assertIn("if (deniedRequest) it.denials++ else it.failures++", commands)

    def test_prompt_inspection_keeps_service_bound(self):
        from unittest.mock import patch
        import adb
        button = {"resource-id": f"{adb.PKG}:id/prompt_allow", "text": "Allow once",
                  "bounds": "[20,30][80,90]"}
        import base64
        import json

        def row(nodes):
            return "Row: 0 snapshot=" + base64.b64encode(json.dumps({"nodes": nodes}).encode()).decode()

        with patch.object(adb.subprocess, "run") as query:
            query.return_value.stdout = row([button])
            self.assertEqual(adb._center(adb.wait_prompt()), (50, 60))
            query.assert_called_once_with(
                ["adb", "shell", "content", "query", "--uri", f"content://{adb.PKG}.prompt"],
                capture_output=True, text=True, check=True, timeout=5)
            query.return_value.stdout = row([dict(button, text="Acknowledge")])
            self.assertIsNotNone(adb.prompt_allow())
            query.return_value.stdout = row([])
            self.assertIsNone(adb.prompt_allow())
            query.return_value.stdout = "No result found."
            with self.assertRaises(AssertionError):
                adb.prompt_ui()

    def test_missing_target_and_cancelled_prompt(self):
        ask = body(source("Commands.kt"), "ask")
        self.assertIn("approval timed out or was cancelled", ask)
        self.assertLess(ask.index("if (detail.unavailable)"), ask.index("val result = command()"))
        self.assertIn("return preview.missingTarget()", source("Commands.kt"))
        prompt = body(source("MimicService.kt"), "showPrompt")
        self.assertIn("setText(R.string.prompt_acknowledge)", prompt)
        self.assertIn("contentDescription = text", prompt)

    def test_revoke_and_transient_foreground(self):
        self.assertIn("Sessions.revoked(id)", body(source("TokenStore.kt"), "drop"))
        revoked = body(source("Sessions.kt"), "revoked")
        self.assertIn("current?.client == id", revoked)
        self.assertLess(revoked.index("finish()"), revoked.index("state.stop()"))
        controls = source("SessionControls.kt")
        self.assertLess(controls.index("now - since < 180"), controls.index("Sessions.badge("))
        worker = body(source("MimicService.kt"), "settledForeground")
        self.assertIn('front != null && front != "com.android.systemui"', worker)
        self.assertIn("forgetScreen()", worker)
        self.assertIn("interruptPrompt()", body(source("MimicService.kt"), "disconnected"))

    def test_preview_binding_and_generic_refusals(self):
        commands = source("Commands.kt")
        self.assertLess(commands.index("SessionPolicy.oversized"), commands.index("SessionPolicy.preview"))
        self.assertIn('if (e.message == Blocklist.PASSWORD_ERROR) Blocklist.VERIFY_ERROR', commands)
        self.assertIn("Sessions.expect(control)", commands)
        service = source("MimicService.kt")
        self.assertIn("return NodeTree.control(node)", body(service, "preflight"))
        self.assertIn("expected.get() != NodeTree.control(node, target)", source("Sessions.kt"))
        preflight = body(service, "preflight")
        self.assertLess(preflight.index("check(promptTurn.isHeldByCurrentThread)"), preflight.index("firstMatch"))
        self.assertIn("return NodeTree.control(node, target)", preflight)
        self.assertIn("if (initial != Permissions.Decision.DENY && !selector && onScreen(cls))", commands)
        click = body(service, "clickNode")
        self.assertIn("clickable(node) != n", click)
        self.assertIn("return n.performAction", click)
        self.assertNotIn("tap(", click)
        self.assertNotIn("while (", click)
        for name in ("clickNode", "setNodeText"):
            code = body(service, name)
            self.assertLess(code.index("Sessions.verify(node, n)" if name == "clickNode" else "Sessions.verify(node)"), code.index("performAction"))
        strings = (SRC.parents[3] / "res/values/strings.xml").read_text()
        self.assertIn("Back may discard unsaved", strings)
        self.assertNotIn("exactly this", strings)
        self.assertIn("Reopen previous app", source("MainActivity.kt"))


class DurableChangesTest(unittest.TestCase):
    def assertOrder(self, code, *steps):
        for step in steps:
            self.assertIn(step, code)
        order = [code.index(step) for step in steps]
        self.assertEqual(order, sorted(order), steps)

    def test_file_is_replaced_whole_and_failure_is_reported(self):
        # the new content is on disk before it gets the name, and then the name is too.
        file = source("StateFile.kt")
        self.assertOrder(body(file, "prepare"), "FileOutputStream(next)", "it.write(content)", "it.fd.sync()")
        self.assertIn("Os.rename(next.path, file.path)", body(file, "land"))
        self.assertOrder(body(file, "sync"), "Os.open(dir.path,", "Os.fsync(fd)", "Os.close(fd)")
        # a directory that cannot be synced is not taken for one that was.
        self.assertNotRegex(body(file, "sync"), r"catch|errno")
        self.assertNotIn("EINVAL", file)
        self.assertEqual(file.count("FileOutputStream("), 1)
        storage = source("Storage.kt")
        # the lock is held for the last check and the rename together, and for nothing slow.
        self.assertOrder(body(storage, "write"), "encode(state, open).also { file.prepare(it) }", "return Written.FAILED",
                         "val landed = try {",
                         "Access.exclusive { wanted().also { if (it) { renaming = true; file.land() } } }\n",
                         "if (landed != true) {", "return if (landed == null) Written.FAILED else Written.DROPPED",
                         "onDisk = state", "synced = sync(file)", "return Written.LANDED")
        self.assertEqual(body(storage, "write").count("Access."), 1)
        self.assertIn("== Written.LANDED && synced", body(storage, "flush"))
        # nothing goes to disk any other way.
        self.assertEqual((storage.count(".prepare("), storage.count(".land()")), (1, 1))
        for name in ("Storage.kt", "TokenStore.kt", "Permissions.kt"):
            self.assertNotRegex(source(name), r"getSharedPreferences|\.edit\(\)", name)
        for name, failed in (("save", "!done"), ("give", "given == null"), ("retry", "!done")):
            self.assertRegex(body(storage, name), r"\{\n\s+requireWorker\(\)\n")
            self.assertIn(f"if ({failed}) throw NotSaved()", body(storage, name))
        guard = body(storage, "requireWorker")
        self.assertIn("Looper.myLooper() != Looper.getMainLooper()", guard)
        self.assertIn("!Access.held()", guard)

    def test_clients_and_grants_are_saved_and_removed_together(self):
        storage = source("Storage.kt")
        encode = body(storage, "encode")
        self.assertIn("TokenStore.encode(state.clients)", encode)
        self.assertIn("Permissions.encode(list)", encode)
        tokens = source("TokenStore.kt")
        self.assertIn("s.copy(clients = s.clients.filterNot { it.id == id }, rules = s.rules - id)", body(tokens, "drop"))
        self.assertIn("it.copy(clients = emptyList(), rules = emptyMap())", body(tokens, "beginClear"))
        # a new state is only made from an old one, so that none loses the blocklist.
        for path in SRC.glob("*.kt"):
            if path.name != "Storage.kt":
                self.assertNotRegex(source(path.name), r"\bState\(emptyList|Storage\.State\(", path.name)

    def test_disk_is_first_read_off_the_main_thread_and_without_the_lock(self):
        storage = source("Storage.kt")
        self.assertOrder(body(storage, "load"), "if (loaded()) return", "requireWorker()", "read(ctx)")
        self.assertEqual(len(re.findall(r"\bfind\(ctx\)", storage)), 1)
        self.assertIn("find(ctx)", body(storage, "read"))
        self.assertOrder(body(source("TokenStore.kt"), "redeem"), "Storage.load(ctx)", "permit.commit {")
        ui = source("MainActivity.kt")
        self.assertIn("if (!Storage.loaded()) SAVER.execute { Storage.load(applicationContext) }", body(ui, "onResume"))
        self.assertEqual(ui.count("Storage.load("), 1)
        # nothing can be changed, or listed, before that.
        self.assertOrder(body(ui, "refresh"), "val loaded = Storage.loaded()",
                         "listOf(R.id.start_pairing, R.id.legacy_token, R.id.clear_paired)", "isEnabled = loaded",
                         "if (!loaded) {", "TokenStore.list(this)")

    def test_damaged_storage_lets_nobody_in(self):
        storage = source("Storage.kt")
        contents = body(storage, "contents")
        self.assertOrder(contents, "== digest(json)", "JSONObject(", 'val version = outer.getInt("version")',
                         "check(version == VERSION)", "Vault.open(")
        self.assertOrder(body(storage, "find"), "contents(content)", "decode(found)", "return state")
        self.assertIn("return State(", body(storage, "decode"))
        self.assertNotIn("catch", contents + body(storage, "decode"))
        for name in ("TokenStore.kt", "Permissions.kt"):
            self.assertNotIn("catch", body(source(name), "decode"), name)
        read = body(storage, "read")
        self.assertOrder(read, "try { find(ctx) } catch (_: Exception) { null }", "inForce = found ?: EMPTY",
                         "unreadable = found == null")
        # it is reported, and not overwritten until the user changes something.
        self.assertOrder(body(storage, "note"),
                         "unreadable -> if (oldFormat) Problem.OLD_FORMAT else Problem.UNREADABLE", "-> null")
        self.assertOrder(body(storage, "flush"), "if (unreadable) return false", "write(ctx, now, open)")
        self.assertOrder(body(storage, "rewrite"), "if (unreadable) return oldFormat", "write(ctx, now, open)")
        self.assertIn("tellStorageProblem()", body(storage, "load"))
        self.assertIn("Storage.Problem.UNREADABLE -> R.string.unreadable", body(source("MainActivity.kt"), "showNotSaved"))
        # only a file that is not there counts as none.
        file = source("StateFile.kt")
        self.assertIn("if (absent(file)) null else file.readBytes()", file)
        self.assertRegex(body(file, "absent"),
                         r"Os\.lstat\(file\.path\)\n\s+false\n\s+\} catch \(e: ErrnoException\) \{\n"
                         r"\s+if \(e\.errno != OsConstants\.ENOENT\) throw e\n\s+true\n")

    def test_old_format_lets_nobody_in_and_is_never_read(self):
        storage = source("Storage.kt")
        # it counts only if there is no new file, and then as one that cannot be read.
        find = body(storage, "find")
        self.assertOrder(find, "oldFormat = false", "file.read()", "if (content != null) {", "return state",
                         "oldFormat = hasOldFiles(ctx)", "check(!oldFormat)", "onDisk = EMPTY", "return EMPTY")
        self.assertNotIn("catch", find)
        # that they are there is enough, and an error is not taken for a no.
        has = body(storage, "hasOldFiles")
        self.assertIn('OLD_FILES = listOf("auth", "perms")', storage)
        self.assertIn('listOf("$it.xml", "$it.xml.bak") }.any { !StateFile.absent(File(dir, it)) }', has)
        self.assertNotRegex(has, r"catch|exists\(\)")
        self.assertEqual(storage.count("OLD_FILES"), 3)  # its definition, hasOldFiles, deleteOldFiles
        # nothing else in the app knows them.
        self.assertFalse((SRC / "LegacyStore.kt").exists())
        for path in SRC.glob("*.kt"):
            self.assertNotRegex(source(path.name), r"LegacyStore|NOT_MOVED", path.name)
            if path.name != "Storage.kt":
                self.assertNotRegex(source(path.name), r'"(auth|perms)"', path.name)
        ui = body(source("MainActivity.kt"), "showNotSaved")
        self.assertIn("Storage.Problem.OLD_FORMAT -> R.string.old_format", ui)
        self.assertIn("val again = problem != null && problem != Storage.Problem.OLD_FORMAT\n", ui)

    def test_old_files_are_deleted_only_by_starting_over(self):
        storage = source("Storage.kt")
        # only once the new file is safe. loading writes nothing, and a flush does not either
        # until the user has changed something.
        self.assertOrder(body(storage, "write"), "file.land()", "synced = sync(file)",
                         "if (synced && oldFormat) {", "deleteOldFiles(ctx)", "oldFormat = false",
                         "return Written.LANDED")
        self.assertEqual(storage.count("deleteOldFiles("), 2)  # the function and its call
        self.assertNotRegex(body(storage, "load"), r"flush|write")
        # the new file counts by then, so a failure may not get out, or change anything.
        self.assertEqual(storage.count("deleteSharedPreferences("), 1)
        self.assertIn("for (name in OLD_FILES) try { ctx.applicationContext.deleteSharedPreferences(name) } "
                      "catch (_: Exception) {}", body(storage, "deleteOldFiles"))

    def test_changes_are_saved_before_they_succeed(self):
        for file, names in (
            ("TokenStore.kt", ("redeem", "mintLegacy", "revoke", "clear", "setMode", "renew", "trustClock")),
            ("Permissions.kt", ("revoke",)),
        ):
            text = source(file)
            for name in names:
                with self.subTest(file=file, function=name):
                    code = body(text, name)
                    # refused up front, before anything has changed.
                    self.assertRegex(code, r"\{\n\s+Storage\.requireWorker\(\)\n")
                    if name == "redeem":
                        self.assertIn("return saved(ctx, minted) ?: throw Access.Revoked()", code)
                        continue
                    # both steps, the second at once. every way out of the first leaves
                    # the save to the second (or, for setMode, has nothing to change).
                    begin = "begin" + name[0].upper() + name[1:]
                    self.assertRegex(code, rf"\b{begin}\(ctx.*\)\(\)\n")
                    exits = re.findall(r"\breturn (.*)", body(text, begin))
                    self.assertTrue(exits)
                    for way in exits:
                        # (mintLegacy has no token to give while the clock is behind.)
                        if way != ("{ null }" if name == "mintLegacy" else "{ false }"):
                            self.assertRegex(way, r"^\{ (Storage\.(save|give)|saved)\(ctx\b.*\}$")
        self.assertIn("Storage.give(ctx, minted.offer)", body(source("TokenStore.kt"), "saved"))

    def test_access_is_given_only_after_it_is_saved(self):
        storage = source("Storage.kt")
        # the offer is written on top of all that is in force. if that changes before the
        # file is replaced, it is not; if it changes after, the offer goes on top of that.
        self.assertOrder(body(storage, "tryGive"), "while (true) {",
                         "Access.exclusive { if (wanted(offer)) Pair(state(ctx), unlogged()) else null }",
                         "val next = offer.change(base)", "write(ctx, next, open + changes) { wanted(offer) && state(ctx) == base }",
                         "if (written == Written.DROPPED) continue",
                         "if (written == Written.FAILED) return if (fail(offer)) null else Given.OVERRULED",
                         "val wanted = waiting.remove(offer)", "if (wanted) inForce = offer.change(state(ctx))",
                         "if (!made) return Given.OVERRULED",
                         "return if (synced) Given.SAVED else Given.UNSYNCED")
        self.assertNotIn("inForce", body(storage, "offer"))
        # in force: read, taken away, or given as above.
        self.assertEqual(len(re.findall(r"\binForce = ", storage)), 3)
        # allow-all, an approval, dropping a denial, and a new client are offers.
        tokens, rules = source("TokenStore.kt"), source("Permissions.kt")
        self.assertRegex(body(tokens, "beginSetMode"),
                         r"if \(mode == Defaults\.MODE_ALLOW_ALL\) \{\n.*\n\s+val offer = Storage\.offer\(.*\n"
                         r"\s+return \{ Storage\.give\(ctx, offer\); true \}\n\s+\}\n")
        self.assertIn("Storage.offer(offer)", body(tokens, "mint"))
        self.assertNotIn("Storage.take(", body(tokens, "mint"))
        self.assertOrder(body(rules, "remember"), "if (allow) return Answer(offer(", "Storage.take(")
        self.assertRegex(body(rules, "beginRevoke"),
                         r"if \(rule != null && !rule\.allow\) \{\n\s+val undeny = offer\(.*\n"
                         r"\s+return \{ Storage\.give\(ctx, undeny\); true \}\n\s+\}\n")

    def test_rule_ids_are_unique(self):
        rules, storage = source("Permissions.kt"), source("Storage.kt")
        # drawn again if any rule in force, or any made before, has the id, under the lock.
        fresh = body(rules, "freshId")
        self.assertOrder(fresh, "check(Access.held())", "Storage.state(ctx).rules.values.flatten()", "id = draw()",
                         "while (id in inForce || id in issued)", "issued.add(id)", "return id")
        self.assertIn("ID_BYTES = 16", rules)
        self.assertIn("Rule(freshId(ctx, draw), cls, target, allow)", body(rules, "remember"))
        self.assertEqual(len(re.findall(r"(?<!class )\bRule\(", rules)), 2)  # remember and decode
        self.assertNotIn("issued.remove", rules)
        # what is dropped is the rule that was found to be an approval or a denial.
        self.assertIn("rules.filterNot { it == rule }", body(rules, "beginRevoke"))
        # saved rules that are ambiguous count as damaged.
        self.assertOrder(body(storage, "decode"), "Permissions.decode(", "Permissions.requireDistinct(rules)",
                         "return State(")
        distinct = body(rules, "requireDistinct")
        self.assertIn("check(ids.toSet().size == ids.size)", distinct)
        self.assertIn("check(list.map { it.subject }.toSet().size == list.size)", distinct)

    def test_client_ids_are_unique(self):
        tokens, storage = source("TokenStore.kt"), source("Storage.kt")
        # 128 bits, and drawn again if any client has the id, or had it since the app started.
        self.assertIn("TOKEN_ID_BYTES = 16", source("Protocol.kt"))
        self.assertIn("ByteArray(Defaults.TOKEN_ID_BYTES)", tokens)
        self.assertOrder(body(tokens, "freshId"), "check(Access.held())", "list(ctx).map { it.id }", "id = draw()",
                         "while (id in inForce || id in issued)", "issued.add(id)", "return id")
        self.assertIn("val id = freshId(ctx, draw)", body(tokens, "mint"))
        self.assertEqual(len(re.findall(r"(?<!class )\bRecord\(", tokens)), 2)  # mint and decode
        self.assertNotRegex(tokens, r"issued\.(remove|clear|retain)")
        # those that were loaded count too, under the lock.
        self.assertOrder(body(tokens, "reserve"), "check(Access.held())", "issued.add(r.id)")
        self.assertOrder(body(storage, "read"), "Access.exclusive {", "inForce = found ?: EMPTY",
                         "TokenStore.reserve(found.clients)")
        # clients may be recovered after a new one got its id, but before it is saved. so that
        # is checked again on what the save starts from, and nothing is written if it is taken.
        self.assertIn("val fits = { s: Storage.State -> s.clients.none { it.id == id } }\n", body(tokens, "mint"))
        self.assertIn("Storage.Offer(id, SUBJECT_CLIENT, again = false, text, fits, stands) {", body(tokens, "mint"))
        self.assertOrder(body(storage, "tryGive"), "if (wanted(offer)) Pair(state(ctx), unlogged()) else null",
                         "if (!offer.fits(base)) return if (fail(offer)) null else Given.OVERRULED\n",
                         "val next = offer.change(base)", "write(ctx, next, open + changes)")
        # and no clients are recovered while it is being saved: both have `saving`.
        self.assertIn("synchronized(saving) { tryGive(ctx, offer)", body(storage, "give"))
        self.assertIn("synchronized(saving) { ((!unreadable || read(ctx))", body(storage, "retry"))
        # all of what the first load does with it held, and nothing else.
        self.assertRegex(body(storage, "load"),
                         r"val first = synchronized\(saving\) \{\n\s+if \(loaded\(\)\) false else "
                         r"\{ WallClock\.load\(ctx\); AppState\.recover\(ctx\); read\(ctx\); note\(\); true \}\n\s+\}\n")
        self.assertEqual(len(re.findall(r"(?<!fun )\bread\(ctx\)", storage)), 2)
        # saved clients that are ambiguous count as damaged.
        self.assertOrder(body(storage, "decode"), "TokenStore.decode(", "TokenStore.requireDistinct(clients)",
                         "return State(clients, rules, Blocklist.decode(all))")
        self.assertIn("check(records.map { it.id }.toSet().size == records.size)", tokens)

    def test_late_result_does_not_replace_a_newer_credential(self):
        ui = source("MainActivity.kt")
        # each of these outdates what was asked for before it.
        pairing, rest = ui.split("R.id.start_pairing)", 1)[1].split("R.id.legacy_token)", 1)
        legacy, rest = rest.split("R.id.clear_paired)", 1)
        clear = rest.split("R.id.sw_master)", 1)[0]
        self.assertOrder(pairing, "presenting++", "TokenStore.startPairing(", "Clipboard.copySecret(this, code, ")
        self.assertOrder(legacy, "val mine = ++presenting", "TokenStore.beginMintLegacy(",
                         "if (mine == presenting && rec != null", "creds.text = getString", "Clipboard.copySecret(this, rec.token, ")
        self.assertOrder(clear, "val mine = ++presenting", "TokenStore.beginClear(",
                         "if (mine == presenting) creds.text = ")
        self.assertRegex(body(ui, "onPause"), r"\{\n\s+presenting\+\+\n")
        # it only ever goes up.
        self.assertEqual(len(re.findall(r"presenting\+\+|\+\+presenting", ui)), 4)
        self.assertEqual(len(re.findall(r"\bpresenting = ", ui)), 1)

    def test_access_that_is_not_synced_is_told_wherever_it_is_given(self):
        storage = source("Storage.kt")
        self.assertOrder(body(storage, "give"), "tryGive(ctx, offer)", "if (given == null) throw NotSaved()",
                         "if (given == Given.UNSYNCED) tellUnsynced(ctx)", "return given")
        tell = body(storage, "tellUnsynced")
        self.assertIn("tell(ctx, R.string.not_synced_toast)", tell)
        toast = body(storage, "tell")
        self.assertRegex(toast, r"Handler\(Looper\.getMainLooper\(\)\)\.post \{ Toast\.makeText\(app, text, .*\.show\(\) \}")
        # it does not depend on the ui or the accessibility service.
        self.assertNotIn("MimicService", tell + toast)

    def test_cancelled_token_is_not_published(self):
        self.assertIn("if (Storage.give(ctx, minted.offer) == Storage.Given.OVERRULED) return null",
                      body(source("TokenStore.kt"), "saved"))
        ui = source("MainActivity.kt")
        self.assertRegex(ui, r"TokenStore\.beginMintLegacy\(.*\{ rec ->\n"
                             r"(\s*\n)*\s+if \(mine == presenting && rec != null && TokenStore\.current\(applicationContext, rec\) != null\) \{\n"
                             r"\s+creds\.text = .*rec\.token\)\n"
                             r"\s+Clipboard\.copySecret\(this, rec\.token, Defaults\.TOKEN_COPY_MS\)\n\s+\}\n\s+\}\n")
        self.assertEqual(ui.count("rec.token"), 2)
        # null is a result there, and not a failure.
        self.assertOrder(body(ui, "change"), "try { Saved(save()) } catch (_: Storage.NotSaved) { null }",
                         "if (saved != null) done(saved.result)", "R.string.not_saved_toast")

    def test_denial_cancels_the_offers_it_covers(self):
        rules, storage = source("Permissions.kt"), source("Storage.kt")
        self.assertIn('earlier == subject || (!allow && target == TARGET_ANY && earlier.startsWith("$cls "))', rules)
        self.assertIn("rule.overrules(it.subject)", body(rules, "remember"))
        # both those being saved and those that wait for "save again".
        self.assertOrder(body(storage, "take"), "val next = change(state(ctx))", "waiting.removeAll(replaces)",
                         "failed.removeAll(replaces)", "inForce = next")

    def test_offer_is_either_waiting_or_failed(self):
        # it moves between the two in one step under the lock, and nowhere else: a retry
        # could otherwise take one from `failed` that the failed save then drops.
        storage = source("Storage.kt")
        self.assertIn("= Access.exclusive { wanted(offer) && waiting.remove(offer) && failed.add(offer) }", body(storage, "fail"))
        self.assertIn("Access.exclusive { offer.again && failed.remove(offer) && waiting.add(offer) }",
                      body(storage, "retry"))
        # each step, and the only functions that take it. tryGive removes what is now in force, and
        # withdraw and wanted what never will be: none puts it in `failed`, the only place that retry
        # takes offers from, so none can be made later.
        for step, places in (("failed.add(", ["fail"]), ("failed.remove(", ["retry"]),
                             ("waiting.remove(", ["withdraw", "tryGive", "wanted", "fail"]), ("waiting.add(", ["enqueue", "retry"])):
            self.assertEqual(storage.count(step), len(places), step)
            for name in places:
                self.assertEqual(body(storage, name).count(step), 1, (step, name))
        self.assertRegex(body(storage, "withdraw"),
                         r"\A    fun withdraw\(offer: Offer\) \{\n\s+Access\.exclusive \{ waiting\.remove\(offer\) \}\n\Z")
        self.assertIn("for (offer in if (done) failures() else emptyList())", body(storage, "retry"))
        self.assertIn("= Access.exclusive { failed.toList() }", storage)
        self.assertNotIn("finally", body(storage, "give"))

    def test_offer_that_does_not_stand_any_more_is_dropped_for_good(self):
        storage, rules, commands = source("Storage.kt"), source("Permissions.kt"), source("Commands.kt")
        # asked before anything is written, and again with the lock that the rename has too.
        self.assertRegex(body(storage, "wanted"),
                         r"\{\n\s+if \(offer in waiting && !offer\.stands\(\)\) waiting\.remove\(offer\)\n"
                         r"\s+return offer in waiting\n")
        self.assertEqual(storage.count("wanted(offer)"), 3)
        self.assertEqual(storage.count(".stands()"), 1)
        # an approval hangs on the token of its request, also when it is saved again later.
        self.assertRegex(rules, r"allow: Boolean, stands: \(\) -> Boolean,\n")  # no default to forget
        self.assertIn("offer(tokenId, rule, R.string.not_saved_allow, stands, change)", body(rules, "remember"))
        self.assertIn("Sessions.save(grant, receipt, epoch, stands)",
                      body(commands, "ask"))
        access = source("Access.kt")
        self.assertOrder(body(commands, "ask"), "val stands = permit.approvalStanding()", "service.promptPermission(",
                         "Sessions.save(")
        self.assertOrder(access, "val snapshot = exclusive { Triple(epochs.clone(), trust, Sessions.epoch()) }", "snapshot.second === trust",
                         "fun approvalStanding()", "arrival.samePolicy() && valid()")
        self.assertOrder(body(access, "trustChanged"), "check(held())", "trust = Any()")
        self.assertIn("!arrival.retired() && surfaces.any { arrival.unchanged(it) } && client()", access)
        self.assertIn("epochs[surface.ordinal] == seen[surface.ordinal]", access)
        self.assertOrder(body(access, "retire"), "if (!retired) TokenStore.cancelPairing()", "retired = true")
        self.assertOrder(body(access, "switch"), "if (block())", "TokenStore.cancelPairing()")
        self.assertNotIn("cancelPairing", body(access, "trustChanged"))
        for method in ("take", "tryGive", "read"):
            self.assertOrder(body(storage, method), "inForce = ", "Access.trustChanged()")
        self.assertIn('if (kind == "require_approval" || kind == "bind_address") Access.trustChanged()',
                      body(source("AppState.kt"), "record"))
        self.assertNotIn("cancelPairing", body(storage, "tryGive"))
        for method in ("take", "offer", "read"):
            self.assertIn("TokenStore.cancelPairing()", body(storage, method))
        self.assertNotIn("cancelPairing", body(storage, "enqueue"))
        self.assertIn('if (kind != "surface") TokenStore.cancelPairing()', body(source("AppState.kt"), "record"))
        self.assertOrder(body(source("TokenStore.kt"), "mint"), "val epoch = pairingEpoch", "epoch === pairingEpoch",
                         "fits, stands", "if (kind == Defaults.KIND_PAIRED) Storage.enqueue(offer)")
        # No pending offer exists while the command runs. Recheck before publication.
        self.assertOrder(body(commands, "ask"), "val result = command()", "result.ok && !result.late",
                         "permit.check()\n                Sessions.save(", "service.endPromptTurn()")
        save = body(source("Sessions.kt"), "save").split(".commit()", 1)[1]
        self.assertOrder(save, "Access.exclusive {", "state.epoch === epoch", "current === receipt",
                         "stands()", "!state.paused", "state.grant = grant")
        # by the token's end as it was when the request came in, and only until the clock counts anew.
        self.assertRegex(body(source("TokenStore.kt"), "standing"),
                         r"val era = WallClock\.era\(\)\n"
                         r"\s+return \{ WallClock\.isCurrent\(era\) && current\(ctx, record\) != null \}\n")

    def test_remembered_answer_is_saved_and_its_failure_is_told(self):
        self.assertOrder(body(source("Sessions.kt"), "save"), ".commit()", "if (saved &&", "else forget()", "tellNotSaved()")
        answer = body(source("Permissions.kt"), "saveAnswer")
        self.assertOrder(answer, "Storage.give(ctx, answer.approval)", "Storage.save(ctx)",
                         "catch (_: Storage.NotSaved)", "tellNotSaved()")

    def test_ui_tells_what_failed_and_offers_to_retry(self):
        ui = source("MainActivity.kt")
        self.assertIn("R.string.not_saved_toast", body(ui, "change"))
        # the failures count by themselves, whether or not the file is out of date.
        self.assertIn("showNotSaved(Storage.problem(), Storage.failures())", body(ui, "refresh"))
        self.assertIn("if (problem == null && failures.isEmpty() && !WallClock.needsCheckpoint()) return", body(ui, "showNotSaved"))
        self.assertIn("Storage.retry(applicationContext)", body(ui, "showNotSaved"))
        self.assertIn("Storage.onChanged = storageListener", ui)

    def test_ui_takes_access_away_at_once_and_saves_off_the_main_thread(self):
        ui = source("MainActivity.kt")
        change = "mintLegacy|revoke|clear|setMode|renew|trustClock"
        self.assertNotRegex(ui, rf"\b(TokenStore|Permissions)\.({change})\(")
        calls = re.findall(r"(.*)\b(?:TokenStore|Permissions)\.begin[A-Z]\w*\(", ui)
        self.assertEqual(len(calls), 6)
        self.assertNotIn("beginSetMode", ui)
        for before in calls:
            self.assertTrue(before.endswith("change({ "), before)
        self.assertOrder(body(ui, "change"), "val save = begin()", "SAVER.execute {", "save()")
        # nothing but saving waits in that line: not the log, and least of all an export, which
        # may hang in whatever app has the file.
        self.assertEqual(re.findall(r"\bSAVER\b.*", ui),
                         ["SAVER.execute { Storage.load(applicationContext) }", "SAVER.execute {",
                          "SAVER = Executors.newSingleThreadExecutor()"])
        self.assertIn("AUDITOR.execute {", body(ui, "refreshAudit"))
        self.assertIn("AuditExport.start(app, { app.contentResolver.openOutputStream(to) }) {", body(ui, "onActivityResult"))
        self.assertEqual(ui.count("openOutputStream("), 1)
        self.assertOrder(body(ui, "confirmClearAudit"), "AUDITOR.execute {", "AuditLog.clear(app)")
        self.assertRegex(body(ui, "refresh"), r"\{\n\s+if \(changing > 0 && clients\.childCount > 0\) return")
        # the first step may not wait for the disk.
        tokens, rules = source("TokenStore.kt"), source("Permissions.kt")
        for text, name in ((tokens, "beginRevoke"), (tokens, "beginClear"), (tokens, "beginMintLegacy"),
                           (tokens, "beginSetMode"), (tokens, "beginRenew"), (tokens, "beginTrustClock"),
                           (rules, "beginRevoke")):
            for line in body(text, name).splitlines():
                if re.search(r"\b(Storage\.(save|give)|saved)\(", line):
                    self.assertRegex(line, r"^\s+return \{ ", name)


class LaunchTargetTest(unittest.TestCase):
    assertOrder = DurableChangesTest.assertOrder

    def setUp(self):
        self.text = source("Commands.kt")

    def test_arguments_are_read_in_one_place(self):
        resolve = body(self.text, "resolveLaunch")
        for key in ("PACKAGE", "COMPONENT", "ACTION", "URI"):
            uses = re.findall(rf"\bExtras\.{key}\b", self.text)
            self.assertEqual(len(uses), 1, key)
            self.assertIn(f"Extras.{key}", resolve)

    def test_resolved_once_and_started_from_that(self):
        self.assertEqual(self.text.count("resolveLaunch("), 2)  # the function and its call
        guarded = body(self.text, "runGuarded")
        self.assertIn("resolveLaunch(ctx, get)", guarded)
        self.assertOrder(guarded, "(launch?.target ?: targetOf(cls)).also {", "entry.target = it", "requireUnblocked(ctx, cls, it)", "val initial = decide()", "initial != Permissions.Decision.DENY", "MimicService.instance?.preflight(target, action, get)")
        self.assertIn("start(ctx, launch, get)", guarded)
        self.assertEqual(self.text.count("startActivity("), 1)
        self.assertIn("val intent = launch.intent", body(self.text, "start"))
        # nor can a launch get around runGuarded.
        self.assertNotIn("LAUNCH", body(self.text, "run"))
        self.assertNotIn("LAUNCH", body(self.text, "dispatch"))

    def test_mismatch_is_refused_and_the_rest_is_bound_to_the_target(self):
        resolve = body(self.text, "resolveLaunch")
        self.assertRegex(resolve, r"pkg != component\.packageName\)\n\s+throw IllegalArgumentException")
        self.assertIn("asked(ctx, component.packageName, Intent().setComponent(component))", resolve)
        self.assertIn("asked(ctx, pkg, intent.setPackage(pkg))", resolve)
        self.assertIn("asked(ctx, found.packageName, intent.setComponent(found))", body(self.text, "resolveImplicit"))

    def test_launcher_entries_also_show_the_resolved_intent(self):
        resolve = body(self.text, "resolveLaunch")
        self.assertOrder(resolve, "if (component in launcherEntries(ctx, component.packageName))",
                         "asked(ctx, component.packageName, launcherEntry(component))", "else asked(")
        self.assertIn("launcherEntries(ctx, pkg).firstOrNull()?.let { asked(ctx, pkg, launcherEntry(it)) }", resolve)
        self.assertEqual(len(re.findall(r"\bLaunch\(", resolve + body(self.text, "resolveImplicit"))), 2)
        self.assertIn("Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg)",
                      body(self.text, "launcherEntries"))
        # android's own prefers CATEGORY_INFO.
        for path in SRC.glob("*.kt"):
            self.assertNotIn("getLaunchIntentForPackage", source(path.name), path.name)
        # a blocked app is refused before anything about the intent can be.
        self.assertOrder(body(self.text, "asked"), "if (Blocklist.blocks(ctx, target)) throw Blocklist.Refused(Blocklist.ERROR)",
                         "Launch(target, intent, shown = describe(intent))")
        # whatever the mode, the grants, or the approval switch say.
        self.assertOrder(body(self.text, "runGuarded"), "Permissions.decision(", "scope?.covers(",
                         "launch.shown != null",
                         "if (mustAsk && decided == Permissions.Decision.ALLOW) Permissions.Decision.ASK else decided")
        # all of it is shown, and the answer is not remembered.
        describe = body(self.text, "describe")
        for part in ("intent.action", "intent.dataString", "intent.`package`", "intent.component", "plain(it)",
                     "require(text.length <= Defaults.INTENT_SHOWN_MAX)"):
            self.assertIn(part, describe)
        self.assertNotRegex(describe, r"take\(|substring|ellipsi")
        self.assertIn("promptPermission(record.label, record.id, cls, target, shown, promptBy, permit, capOnly, detail)", body(self.text, "ask"))
        prompt = body(source("MimicService.kt"), "showPrompt")
        self.assertIn("getString(R.string.prompt_intent_fmt, SessionPolicy.maskIntent(it))", prompt)
        self.assertIn("!capOnly && intent == null && preview?.eligible == true", prompt)
        self.assertIn("shown == null && !capOnly && detail.eligible", body(self.text, "ask"))

    def test_chooser_is_refused(self):
        # what android would start is not among the matches, so there is no intent to start.
        self.assertRegex(body(self.text, "resolveImplicit"),
                         r"if \(found == null \|\| found !in matches\)\n\s+return Launch\(\"\(intent\)\", null, ")
        self.assertIn("val intent = launch.intent ?: return fail(", body(self.text, "start"))


class BlocklistTest(unittest.TestCase):
    assertOrder = DurableChangesTest.assertOrder

    def test_seed(self):
        seed = re.findall(r'(?m)^        "([^"]+)" to "', source("Blocklist.kt"))
        self.assertEqual(len(seed), len(set(seed)))
        for pkg in seed:
            self.assertRegex(pkg, r"^[A-Za-z]\w*(\.[A-Za-z]\w*)+$")
        # one of each kind that must be there.
        for pkg in ("com.google.android.apps.authenticator2", "com.x8bit.bitwarden", "com.bbva.bbvacontigo",
                    "com.paypal.android.p2pmobile",
                    # these two have a new app, and the old one may still be installed.
                    "es.unicajabanco.app", "es.univia.unicajamovil", "com.rsi.nba", "com.rsi"):
            self.assertIn(pkg, seed)
        # the docs say of each how sure it is.
        design = (SRC.parents[6] / "DESIGN.md").read_text(encoding="utf-8")
        for pkg in seed:
            self.assertIn(f"`{pkg}`", design)

    def test_checked_before_grants_and_again_before_a_launch(self):
        commands = source("Commands.kt")
        # it is outside what depends on approval, the mode, or the grants.
        self.assertOrder(body(commands, "runGuarded"), "requireUnblocked(ctx, cls, it)",
                         "Permissions.decision(", "scope?.covers(")
        # the very name that prompts and errors have in them, and then the screen.
        self.assertOrder(body(commands, "requireUnblocked"),
                         "if (Blocklist.blocks(ctx, target)) throw Blocklist.Refused(Blocklist.ERROR)",
                         "requireTouchable(target)", "requireAllowed(target)")
        self.assertOrder(body(commands, "start"), "if (Blocklist.blocks(ctx, launch.target)) return fail(Blocklist.ERROR)",
                         "launch.problem", "startActivity(")
        self.assertIn('ERROR = "blocked"\n', source("Blocklist.kt"))

    def test_blocked_app_is_never_named(self):
        # it may be blocked, or have come and gone, after the first check.
        commands, service = source("Commands.kt"), source("MimicService.kt")
        self.assertOrder(body(commands, "denied"), "if (Blocklist.blocks(ctx, target)) fail(Blocklist.ERROR)",
                         "targetLabel(target)")
        self.assertEqual(commands.count("targetLabel(target)"), 1)
        self.assertIn('if (Blocklist.blocks(ctx, launch.target)) fail(Blocklist.ERROR) else fail("launch failed: ',
                      body(commands, "start"))
        self.assertOrder(body(service, "promptPermission"), "screen.tryLock(",
                         "if (Blocklist.blocks(this, target)) throw", "showPrompt(")
        # what a refusal says is fixed, whatever is on screen.
        for path in SRC.glob("*.kt"):
            for said in re.findall(r"(?<!class )\bRefused\((.*?)\)", source(path.name)):
                self.assertRegex(said, r"^Blocklist\.([A-Z]+_)?ERROR$", path.name)
        for name, text in re.findall(r"const val (\w*ERROR) = (.*)", source("Blocklist.kt")):
            self.assertRegex(text, r'^"[^"$]*"$', name)

    def test_checked_right_before_every_act_and_read(self):
        service = source("MimicService.kt")
        for name, check, act in (
            ("swipe", "requireSteady(app, x1, y1, x2, y2, press = true, meanwhile)", "dispatchSync("),
            ("dragHold", "requireSteady(app, x1, y1, x2, y2, press = false)", "dispatchSync("),
            ("globalNav", "requireTouchable(app)", "performGlobalAction("),
            ("clickNode", "requireClick(app, n)", "n.performAction("),
            ("setNodeText", "requireTouchable(app)", "node.performAction("),
            ("activeRoot", "requireAllowed(app)", "appRoot()"),
            ("captureScreenshot", "requireCapturable(app)", "shoot("),
            # and what these go by.
            ("requireGesture", "requireTouchable(app)", "Blocklist.PASSWORD_ERROR"),
            ("requireClick", "requireTouchable(app)", "Blocklist.PASSWORD_ERROR"),
            ("requireTouchable", "allowedRoots(app, input = true)", "Blocklist.OWN_ERROR"),
            ("requireCapturable", "allowedRoots(app)", "Blocklist.PASSWORD_ERROR"),
        ):
            with self.subTest(function=name):
                self.assertOrder(body(service, name), check, act)
        # there is no other way to act: these are all the calls there are.
        for call, count in (("performAction(", 2), ("performGlobalAction(", 1), ("takeScreenshot(", 1),
                            ("dispatchSync(", 4), ("dispatchGesture(", 1), ("shoot(", 2)):
            self.assertEqual(service.count(call), count, call)
        self.assertNotRegex(source("Commands.kt"), r"rootInActiveWindow|performAction|dispatchGesture")
        # every window counts, and one that cannot be told is refused.
        roots = body(service, "allowedRoots")
        for part in ("shown.map", "appRoot()", "Blocklist.blocks(", "Blocklist.UNKNOWN_ERROR",
                     "front == null || shown.none { it.id == active?.windowId }"):
            self.assertIn(part, roots)
        self.assertIn("isOwn(it) }) throw", body(service, "requireTouchable"))

    def test_gestures_and_prompts_take_turns(self):
        service = source("MimicService.kt")
        # a gesture has the lock from its checks until it has ended.
        self.assertRegex(body(service, "swipe"),
                         r"return withScreen\(lasts, endBy\) \{\n\s+requireSteady\(.*\n\s+dispatchSync\(")
        self.assertRegex(body(service, "dragHold"),
                         r"return withScreen\(lasts \+ Defaults\.SCROLL_HOLD_MS, endBy\) \{\n\s+requireSteady\(.*\n"
                         r"\s+val end = endOf\(lasts \+ Defaults\.SCROLL_HOLD_MS, endBy\)\n\s+val moved = dispatchSync\(")
        self.assertRegex(body(service, "withScreen"), r"if \(!screen\.tryLock\(.*\)\)\n\s+throw .*\n\s+try \{\n\s+return block\(\)\n"
                                                      r"\s+\} finally \{\n\s+screen\.unlock\(\)\n")
        self.assertEqual(service.count("screen.unlock()"), 3)  # withScreen, promptPermission, betweenGestures
        # one that timed out has let go of the lock, and still counts.
        self.assertOrder(body(service, "betweenGestures"), "if (!screen.tryLock()) return false", "try {",
                         "if (gestureUnended()) return false", "change()", "} finally {", "screen.unlock()")
        self.assertIn("betweenGestures { if (!promptUp()) attach() }", body(service, "attachControls"))
        # after all other checks, the app in front and the windows are looked at once more.
        self.assertOrder(body(service, "requireSteady"), "check(screen.isHeldByCurrentThread)",
                         "if (promptUp()) throw Blocklist.Refused(Blocklist.OWN_ERROR)",
                         "val before = requireGesture(", "meanwhile()", "requireTouchable(app)", "== before) return",
                         "throw Blocklist.Refused(Blocklist.MOVING_ERROR)")
        # only tests put something in between.
        self.assertNotRegex(source("Commands.kt"), r"meanwhile|service\.(tap|longPress|swipe|scroll)\(.*\) \{")
        # a prompt counts as up before it is shown, and until it has been taken down.
        self.assertOrder(body(service, "promptPermission"), "check(promptTurn.isHeldByCurrentThread)",
                         "screen.tryLock(", "if (gestureUnended() ||", "promptsUp.incrementAndGet()", "screen.unlock()",
                         "|| !removePrompt()) {", "showPrompt(", "shown.set(overlayView)",
                         "mainHandler.post { settlePrompt(shown.get()) }")
        self.assertEqual(len(re.findall(r"promptsUp\.\w+AndGet\(", service)), 2)
        # its own window has to be confirmed gone first, and that is tried until it is.
        self.assertOrder(body(service, "settlePrompt"), "shown === overlayView && !removePrompt()",
                         "mainHandler.postDelayed({ settlePrompt(shown) }", "return", "promptsUp.decrementAndGet()")
        self.assertOrder(body(service, "removePrompt"), "removeViewImmediate(v)", "catch (e: RuntimeException)",
                         "if (v.parent != null || v.isAttachedToWindow) return false", "overlayView = null\n        return true")
        self.assertEqual(service.count("overlayView = null"), 1)
        self.assertIn("if (promptUp() || roots.any { isOwn(it) }) throw", body(service, "requireTouchable"))
        self.assertIn("!promptUp() &&", body(service, "awaitPromptGone"))
        # android may replace the service meanwhile.
        shared = service.split("companion object {", 1)[1].split("\n    }\n", 1)[0]
        for name in ("promptTurn", "screen", "promptsUp", "unended"):
            self.assertIn(f"private val {name} = ", shared)

    def test_screen_is_not_let_go_while_a_gesture_may_still_run(self):
        service, protocol = source("MimicService.kt"), source("Protocol.kt")
        self.assertOrder(body(service, "swipe"), "require(durationMs <= Defaults.GESTURE_MAX_MS)",
                         "return withScreen(lasts, endBy) {", "dispatchSync(gesture, endOf(lasts, endBy))")
        # it waits for as long as the gesture takes, and an interrupt does not cut that short.
        dispatch = body(service, "dispatchSync")
        self.assertOrder(dispatch, "check(screen.isHeldByCurrentThread)", "send(gesture, ",
                         "if (!started) return false", "awaitEnd(latch, deadline)", "unended.set(latch)",
                         "val up = latch.count == 0L && (lifts || !ok.get())",
                         "if (up || instance !== this) unended.compareAndSet(latch, null)")
        self.assertIn("SystemClock.uptimeMillis() + lastsMs + Defaults.GESTURE_MARGIN_MS", body(service, "endOf"))
        self.assertNotIn(".await(", dispatch)
        self.assertOrder(body(service, "awaitEnd"), "while (true) {", "return latch.await(deadline - ",
                         "catch (_: InterruptedException) {", "interrupted = true", "} finally {",
                         "if (interrupted) Thread.currentThread().interrupt()")
        self.assertGreater(int(re.search(r"GESTURE_MARGIN_MS = ([\d_]+)L", protocol).group(1)), 0)

    def test_a_scroll_that_was_not_lifted_counts_as_unended(self):
        service = source("MimicService.kt")
        # completing the move does not lift the finger, and only what lifts it clears unended.
        dispatch = body(service, "dispatchSync")
        self.assertIn("val lifted = { latch.countDown(); unended.compareAndSet(latch, null) }", dispatch)
        self.assertIn("{ ok.set(true); if (lifts) lifted() else latch.countDown() }", dispatch)
        self.assertRegex(dispatch, r"fun onCancelled\(.*\) \{ lifted\(\) \}")
        # besides that, only a service that comes or goes does.
        self.assertEqual(service.count("unended.set(null)"), 2)
        self.assertNotIn("unended.set(null)", dispatch)
        # the hold is tried unless the finger is known to be up.
        self.assertEqual(service.count("lifts = false"), 1)
        self.assertOrder(body(service, "dragHold"), "addStroke(move)", "lifts = false)",
                         "if (!moved && !gestureUnended()) false", "else dispatchSync(", "addStroke(hold)",
                         "send = lift) && moved")

    def test_no_gesture_outlasts_the_broadcast_window(self):
        service, commands, receiver = source("MimicService.kt"), source("Commands.kt"), source("CommandReceiver.kt")
        self.assertIn("val endBy = arrived + Defaults.INTENTS_WINDOW_MS\n", receiver)
        self.assertIn("promptBy, client, endBy)", receiver)
        # it goes by what the gesture lasts, also by default, and not by what was asked for.
        self.assertNotIn("Extras.DURATION", receiver)
        self.assertIn("if (end > endBy) throw OutOfTime()", body(service, "endOf"))
        # the wait for the screen leaves enough time, and what the checks took counts too.
        self.assertOrder(body(service, "withScreen"), "val spareMs = endBy - endOf(lastsMs, endBy)",
                         "screen.tryLock(minOf(Defaults.GESTURE_WAIT_MS, spareMs), TimeUnit.MILLISECONDS)",
                         # a wait that endBy cut short counts as out of time.
                         "throw if (spareMs < Defaults.GESTURE_WAIT_MS) OutOfTime() else ")
        for name in ("swipe", "dragHold"):
            self.assertOrder(body(service, name), "requireSteady(", "endOf(")
        # no command leaves it out.
        calls = re.findall(r"service\.(?:tap|longPress|swipe|scroll|clickNode)\(.*", commands)
        self.assertEqual(len(calls), 7)
        for call in calls:
            self.assertIn(", endBy)", call)
        self.assertEqual(commands.count("catch (_: MimicService.OutOfTime)"), 2)  # both kinds of scroll

    def test_time_in_line_counts_towards_the_prompt_deadline(self):
        service, receiver = source("MimicService.kt"), source("CommandReceiver.kt")
        # one deadline, for the turn, the screen, and the answer. nothing waits without one.
        self.assertIn("promptTurn.tryLock(spare(by), TimeUnit.MILLISECONDS)", service)
        self.assertOrder(body(service, "promptPermission"), "screen.tryLock(spare(by), TimeUnit.MILLISECONDS)",
                         "spare(by) < 0) throw", "latch.await(by - SystemClock.uptimeMillis(), ")
        self.assertNotRegex(service, r"lockInterruptibly|withLock|\.lock\(\)")
        # over intents it runs from the arrival of the broadcast, before it is queued.
        self.assertOrder(body(receiver, "onReceive"), "val arrived = SystemClock.uptimeMillis()", "EXECUTOR.execute {",
                         "handle(ctx, intent, arrival, arrived)")
        self.assertIn("val promptBy = arrived + Defaults.PROMPT_TIMEOUT_INTENTS_MS\n", receiver)
        self.assertIn("if (left() <= 0) return failure(", receiver)
        for name in ("HostService.kt", "Mcp.kt"):
            self.assertIn("val promptBy = SystemClock.uptimeMillis() + Defaults.PROMPT_TIMEOUT_HTTP_MS\n", source(name))
        limits = {k: int(v.replace("_", "")) for k, v in
                  re.findall(r"const val (\w+_MS) = ([\d_]+)L", source("Protocol.kt"))}
        self.assertLess(limits["PROMPT_MIN_MS"], limits["PROMPT_TIMEOUT_INTENTS_MS"])
        self.assertLess(limits["PROMPT_TIMEOUT_INTENTS_MS"], limits["INTENTS_WINDOW_MS"])
        self.assertLess(limits["INTENTS_WINDOW_MS"], 10_000)

    def test_prompt_does_not_pass_for_mimics_own_screen(self):
        service = source("MimicService.kt")
        # a prompt counts as up before it is in front, so the check comes after the look.
        self.assertOrder(body(service, "front"), "val root = appRoot()",
                         "if (promptUp()) throw Blocklist.Refused(Blocklist.OWN_ERROR)", "!isPrompt(root)", 'name != "com.android.systemui"', "return name")
        self.assertOrder(body(service, "activeRoot"), "val root = appRoot()",
                         "if (app == packageName && (promptUp() || isPrompt(root))) throw", "return root")
        self.assertIn("if (app == packageName && (promptUp() || !activity)) throw", body(service, "allowedRoots"))
        self.assertIn("root.window?.type != AccessibilityWindowInfo.TYPE_APPLICATION", body(service, "isPrompt"))

    def test_next_prompt_waits_for_the_approved_command(self):
        ask = body(source("Commands.kt"), "ask")
        self.assertOrder(ask, "if (!permit.await { service.takePromptTurn(promptBy) }) {\n"
                         "            entry.log(AuditLog.NOT_ASKED)\n"
                         "            return fail(Blocklist.BUSY_ERROR)\n        }\n"
                         "        try {", "service.promptPermission(",
                         "service.awaitPromptGone()", "val inTime = permit.commit {", "val result = command()", "Sessions.save(", "} finally {",
                         "service.endPromptTurn()")
        self.assertEqual(source("Commands.kt").count("PromptTurn("), 2)

    def test_bound_to_the_app_that_was_authorized(self):
        commands, service = source("Commands.kt"), source("MimicService.kt")
        self.assertIn("if (front != app) throw Blocklist.Refused(Blocklist.FRONT_ERROR)", body(service, "allowedRoots"))
        self.assertIn("if (front != app) throw Blocklist.Refused(Blocklist.FRONT_ERROR)", body(service, "activeRoot"))
        self.assertIn("if (owner != app && !system) throw", body(service, "requireGesture"))
        # it is the one that was authorized, all the way down, and never looked up again.
        self.assertIn("run(ctx, action, get, target, endBy)", body(commands, "runGuarded"))
        self.assertEqual(commands.count(".front()"), 1)
        self.assertIn(".front()", body(commands, "targetOf"))
        calls = re.findall(r"\bservice\.(\w+)\((\w*)", commands)
        self.assertGreater(len(calls), 12)
        for name, first in calls:
            if name == "preflight":
                self.assertEqual(first, "target")
            elif name not in ("settledForeground", "refreshControls", "promptPermission", "awaitPromptGone", "foregroundPackage", "takePromptTurn", "endPromptTurn"):
                self.assertEqual(first, "app", name)
        self.assertEqual(commands.count("foregroundPackage()"), body(commands, "waitForeground").count("foregroundPackage()"))
        self.assertEqual(commands.count("settledForeground()"), 2)
        self.assertIn("foreground != target) Sessions.pause()", body(commands, "runGuarded"))
        # each poll and each step of a long command asks again.
        for name in ("waitFor", "scrollFor", "awaitChange"):
            code = commands.split(f"fun {name}(", 1)[1].split("\n    }\n", 1)[0]
            self.assertIn("service.activeRoot(app)", code.split("while (true) {", 1)[1], name)

    def test_screenshot_is_dropped_if_the_windows_changed(self):
        service = source("MimicService.kt")
        self.assertOrder(body(service, "captureScreenshot"), "val changes = windowChanges.get()",
                         "val before = requireCapturable(app)", "shoot(", "Thread.sleep(Defaults.SCREEN_EVENTS_MS)",
                         "val after = requireCapturable(app)",
                         "if (after == before && windowChanges.get() == changes) return shot",
                         "throw Blocklist.Refused(Blocklist.UNSTEADY_ERROR)")
        self.assertIn("windowChanges.incrementAndGet()", body(service, "onAccessibilityEvent"))
        config = (SRC.parents[3] / "res/xml/accessibility_service_config.xml").read_text(encoding="utf-8")
        self.assertRegex(config, r'EventTypes="[^"]*typeWindowStateChanged[^"]*typeWindowsChanged')
        delay = int(re.search(r'notificationTimeout="(\d+)"', config).group(1))
        waits = int(re.search(r"SCREEN_EVENTS_MS = (\d+)L", source("Protocol.kt")).group(1))
        self.assertGreater(waits, delay)

    def test_opening_a_blocked_app_by_its_name_is_refused(self):
        service = source("MimicService.kt")
        for name in ("requireGesture", "requireClick"):
            self.assertIn("requireNotOpening(", body(service, name))
        self.assertIn("opensApps(owner) && Blocklist.named(this, names)", body(service, "requireNotOpening"))
        self.assertIn("Intent.CATEGORY_HOME", body(service, "opensApps"))

    def test_changed_only_in_the_ui_and_saved_like_the_rest(self):
        blocklist, storage = source("Blocklist.kt"), source("Storage.kt")
        for path in SRC.glob("*.kt"):
            if path.name != "MainActivity.kt":
                self.assertNotIn("Blocklist.begin", source(path.name), path.name)
        ui = source("MainActivity.kt")
        self.assertEqual(ui.count("Blocklist.beginRemove("), 1)
        self.assertOrder(body(ui, "confirmUnblock"), "AlertDialog.Builder(this)", "R.string.unblock_seeded_warning",
                         "setPositiveButton(", "Blocklist.beginRemove(", ".show()")
        # blocking is in force at once, unblocking only once it is saved.
        self.assertOrder(body(blocklist, "beginAdd"), "Access.exclusive {", "Storage.take(", "{ Storage.save(ctx) }")
        self.assertOrder(body(blocklist, "beginRemove"), "Storage.offer(", "{ Storage.give(ctx, offer) }")
        self.assertIn("Blocklist.encode(state.blocks)", body(storage, "encode"))
        self.assertNotIn("catch", body(blocklist, "decode"))


class KeepAwakeTest(unittest.TestCase):
    assertOrder = DurableChangesTest.assertOrder

    def test_badge_guards_and_audit(self):
        awake = source("KeepAwake.kt")
        self.assertIn("isKeyguardLocked == false", awake)
        for name in ("begin", "barrier", "render"):
            self.assertIn("!unlocked", body(awake, name))
        self.assertIn('if (!unlocked()) Access.exclusive { clear("locked") }', awake)
        self.assertIn("Context.RECEIVER_NOT_EXPORTED", awake)
        self.assertOrder(body(awake, "windowLost"), 'if (!windowFailed) event("window_failed")',
                         "windowFailed = true", 'clear("window_failed")')
        self.assertNotIn('"window_lost"', awake)
        self.assertIn("windowLost(host)", body(awake, "render"))
        self.assertEqual(awake.count("windowFailed = false"), 2)
        self.assertIn("service === s && id >= 0) windowFailed = false", body(awake, "windowAttached"))
        service = source("MimicService.kt")
        self.assertIn("if (badgeId < 0) failed()", service)
        self.assertIn("if (badge === this) failed()", service)
        self.assertIn("KeepAwake.windowLost(this@MimicService)", service)
        self.assertIn("KeepAwake.windowAttached(this@MimicService, badgeId)", service)
        self.assertIn("if (KeepAwake.windowFailed) R.string.awake_failed", source("MainActivity.kt"))
        self.assertOrder(body(source("Commands.kt"), "runGuarded").split("val decide = {")[1], "KeepAwake.unlocked()",
                         "permit.commit {", "KeepAwake.barrier(cls, unlocked)")
        self.assertOrder(body(awake, "event"), 'setOf("start", "stop_finished", "stop_expired")',
                         'post("routine", counts)', "60_000L", "post(reason)")
        self.assertIn("ticket.owner.take(6)", body(source("AwakeLease.kt"), "badge"))


    def test_lease(self):
        if not (shutil.which("kotlinc") and shutil.which("java")):
            if os.environ.get("CI"):
                self.fail("CI requires kotlinc and java for lease fixtures")
            self.skipTest("requires kotlinc and java")
        with tempfile.TemporaryDirectory() as tmp:
            jar = pathlib.Path(tmp) / "lease.jar"
            fixture = pathlib.Path(__file__).with_name("AwakeLeaseTest.kt")
            subprocess.run(["kotlinc", SRC / "Protocol.kt", SRC / "AwakeLease.kt", fixture,
                            "-include-runtime", "-d", jar], check=True)
            subprocess.run(["java", "-jar", jar], check=True)

    def test_window_is_only_an_indicator(self):
        service = source("MimicService.kt")
        show = service.split("fun showBadge(", 1)[1].split("\n    }", 1)[0]
        for flag in ("FLAG_NOT_TOUCHABLE", "FLAG_NOT_FOCUSABLE", "TYPE_ACCESSIBILITY_OVERLAY",
                     "IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS", "keepScreenOn = true"):
            self.assertIn(flag, show)
        self.assertNotRegex(show, r"setOnClick|record|token|target|packageName")
        self.assertIn("removeViewImmediate", body(service, "hideBadge"))
        self.assertIn("indicator(it)", body(service, "appWindows"))
        self.assertIn("windowPolicy().indicator(window)", body(service, "indicator"))
        self.assertIn("WindowPolicy(badgeId, controls.id, promptId)", body(service, "windowPolicy"))
        policy = source("WindowPolicy.kt")
        for piece in ("TYPE_ACCESSIBILITY_OVERLAY", "id < 0", "controls -> Kind.CONTROLS",
                      "badge -> Kind.BADGE", "id == prompt", "else -> Kind.UNKNOWN"):
            self.assertIn(piece, body(policy, "kind"))
        self.assertIn("Kind.BADGE, Kind.CONTROLS -> true", body(policy, "indicator"))
        self.assertNotRegex(body(policy, "kind"), r"isOwn|promptUp|packageName|root")
        self.assertIn("policy.input(window, owner, packageName)", body(service, "allowedRoots"))
        self.assertIn("WindowPolicy.Kind.PROMPT", body(service, "overlaid"))
        self.assertIn("return SessionPolicy.awaitClearance(", body(service, "awaitPromptGone"))
        ask = body(source("Commands.kt"), "ask")
        self.assertRegex(ask, r"if \(!cleared && \(cls == ActionClass.INTERACT \|\| cls == ActionClass.TYPE\)\) \{\s+entry.log\(AuditLog.REFUSED\)\s+return fail\(Blocklist.CLEARANCE_ERROR\)")
        self.assertIn("identify()", source("SessionControls.kt").split("override fun onAttachedToWindow()", 1)[1].split("}", 1)[0])
        self.assertIn("indicator(window)", body(service, "appRoot"))
        for name in ("allowedRoots", "awaitPromptGone", "requireCapturable"):
            self.assertIn("appWindows()", body(service, name))
        manifest = (SRC.parents[3] / "AndroidManifest.xml").read_text()
        self.assertNotRegex(manifest, "WRITE_SETTINGS|WAKE_LOCK")
        self.assertNotIn("SCREEN_OFF_TIMEOUT", service + source("KeepAwake.kt"))

    def test_revocation_and_cap(self):
        self.assertIn("KeepAwake.revoked()", body(source("Access.kt"), "revoking"))
        self.assertIn('KeepAwake.clear("kill")', body(source("AppState.kt"), "set"))
        self.assertIn("KeepAwake.disconnect(this)", body(source("MimicService.kt"), "disconnected"))
        self.assertOrder(body(source("Commands.kt"), "runGuarded"), "barrier = KeepAwake.barrier(cls, unlocked)",
                         "capOnly = barrier != null", "val mustAsk = capOnly ||")
        self.assertIn("!capOnly && detail.eligible", body(source("Commands.kt"), "ask"))
        prompt = body(source("MimicService.kt"), "showPrompt")
        self.assertIn("if (capOnly) R.string.prompt_cap", prompt)
        self.assertIn("if (!capOnly && intent == null && preview?.eligible == true) View.VISIBLE else View.GONE", prompt)
        self.assertIn("level * 100 <= scale * 15", source("KeepAwake.kt"))
        self.assertIn("!permit.valid()", body(source("KeepAwake.kt"), "begin"))
        self.assertNotIn("setKeepAwake", source("Commands.kt"))


class PasswordTest(unittest.TestCase):
    assertOrder = DurableChangesTest.assertOrder

    def test_password_fixture_toolchain(self):
        root = pathlib.Path(__file__).resolve().parents[1]
        self.assertRegex((root / "mise.toml").read_text(), r'(?m)^kotlin = "2\.1\.21"$')
        for workflow in ("ci.yml", "release.yml"):
            config = (root / ".github/workflows" / workflow).read_text()
            self.assertRegex(config, r"(?m)^ +install_args: .*\bkotlin\b", workflow)
            self.assertRegex(config, r"(?m)^ +run: make (?:lint )?test$", workflow)

    def test_password_tree_fixtures(self):
        if not (shutil.which("kotlinc") and shutil.which("java")):
            if os.environ.get("CI"):
                self.fail("CI requires kotlinc and java for password fixtures")
            self.skipTest("requires kotlinc and java")
        with tempfile.TemporaryDirectory() as tmp:
            jar = pathlib.Path(tmp) / "mask.jar"
            fixture = pathlib.Path(__file__).with_name("PasswordMaskTest.kt")
            subprocess.run(["kotlinc", SRC / "PasswordMask.kt", fixture, "-include-runtime", "-d", jar], check=True)
            subprocess.run(["java", "-jar", jar], check=True)

    def test_every_output_and_query_is_masked(self):
        tree = source("NodeTree.kt")
        # Only classification and internal guards can read raw names. Everything returned
        # to a client, including query candidates, goes through the mask.
        for name, read in (("textOf", "node.text?"), ("descOf", "node.contentDescription?"),
                           ("children", "masks.rawChildren(node)")):
            self.assertOrder(body(tree, name), "if (masks.protectedField(node))", "else", read)
        raw = r"(?<!android)\.text\b|\.contentDescription\b|\.hintText\b|\.getChild\b"
        for name in ("fieldInfo", "names", "textOf", "descOf", "rawChildren"):
            tree = tree.replace(body(tree, name), "")
        self.assertNotRegex(tree, raw)
        self.assertNotRegex(tree, r"stateDescription|tooltipText|\.extras")
        for name in ("matchesQuery", "matchesFilter", "nodeJson", "compactValue",
                     "labelOf", "gatherText"):
            for read in ("textOf(", "descOf("):
                self.assertIn(read, body(tree, name))
        for name in ("walk", "treeJson", "gatherText"):
            self.assertIn("children(masks, node)", body(tree, name))
        for name in ("nodeJson", "compactValue"):
            self.assertIn("labelOf(masks, node)", body(tree, name))
        self.assertIn("inheritedLabel(masks, node)", body(tree, "labelOf"))
        for name in ("namesAt", "namesAround"):
            self.assertIn("names(it)", body(tree, name))
        for name in ("Commands.kt", "MimicService.kt"):
            self.assertNotRegex(source(name), r"\bnode\.(text|contentDescription)\b", name)
        secret = body(tree, "platformSecret")
        self.assertIn("node.isPassword ||", secret)
        self.assertIn("in PASSWORD_TYPES", secret)
        for kind in ("TEXT_VARIATION_PASSWORD", "TEXT_VARIATION_WEB_PASSWORD", "TEXT_VARIATION_VISIBLE_PASSWORD",
                     "NUMBER_VARIATION_PASSWORD"):
            self.assertIn(f"InputType.TYPE_{kind}", tree)

    def test_webview_password_context_without_platform_flags(self):
        tree = source("NodeTree.kt")
        for name in ("at", "names"):
            self.assertIn("rawChildren(node)", body(tree, name))
            self.assertNotRegex(body(tree, name), r"textOf|descOf|protectedField")
        self.assertOrder(body(tree, "names"), "guardNames(platformSecret(node)", "node.isEditable",
                         'endsWith("EditText")', "node.text, node.contentDescription")
        self.assertEqual(tree.count("guardNames("), 1)
        self.assertIn("masks(node).standalone(node)", body(tree, "secret"))
        self.assertIn("TYPE_INPUT_METHOD", body(tree, "masks"))
        self.assertIn("catch (_: IllegalStateException)", body(tree, "masks"))
        for name in ("fieldInfo", "names"):
            self.assertIn("node.className?.toString().orEmpty()", body(tree, name))
        for read in ("node.viewIdResourceName?.substringAfterLast", "node.contentDescription",
                     "node.hintText", "node.text", "node.isEditable", "node.maxTextLength == 1",
                     'endsWith("WebView")', "node.isScrollable", "platformSecret(node)"):
            self.assertIn(read, body(tree, "fieldInfo"))
        tree = source("PasswordMask.kt")
        self.assertIn("if (platformSecret || field) emptyList()", tree)
        self.assertIn("decisions.getOrPut(n)", tree)
        self.assertIn("neighbors.getOrPut(parent)", tree)
        self.assertEqual(tree.count("generateSequence("), 1)
        self.assertIn("Normalizer.Form.NFC", tree)
        self.assertIn("nodes.label(n)", body(tree, "classify"))
        self.assertIn("rawChildren(n).any", body(tree, "classify"))
        # Exercise the literal Kotlin pattern with Python's Unicode letter equivalent.
        pattern = tree.split("val PASSWORD_WORD = Regex(", 1)[1].split("RegexOption.IGNORE_CASE", 1)[0]
        words = "".join(re.findall('"""(.*?)"""', pattern)).replace(r"\p{L}", r"[^\W\d_]")
        self.assertTrue(words)
        self.assertIn("PASSWORD_WORD.containsMatchIn(words)", tree)
        self.assertIn('equals("code", ignoreCase = true)', tree)
        for label in ("Contraseña", "pass_login_label", "clave", "password", "pwd", "PIN", "otp", "verification code", "contraseñas",
                      "código de seguridad", "código", "CVV", "CVC"):
            self.assertRegex(label, re.compile(words, re.I))
        for label in ("search", "shopping", "compass", "postcode"):
            self.assertNotRegex(label, re.compile(words, re.I))

    def test_own_credentials_are_masked(self):
        tree = source("NodeTree.kt")
        self.assertIn("node.viewIdResourceName == CREDENTIAL_ID", body(tree, "platformSecret"))
        self.assertIn('CREDENTIAL_ID = "${BuildConfig.APPLICATION_ID}:id/creds"', tree)
        # it goes by the id of the one view that shows them.
        layout = (SRC.parents[3] / "res/layout/activity_main.xml").read_text(encoding="utf-8")
        self.assertIn('android:id="@+id/creds"', layout)
        self.assertRegex(source("MainActivity.kt"), r"creds = findViewById\(R\.id\.creds\)")

    def test_typing_and_screenshots_are_refused(self):
        service = source("MimicService.kt")
        self.assertOrder(body(service, "setNodeText"), "requireFresh(node)", "node.performAction(")
        # a node that cannot be refreshed is refused, not taken for what it was.
        self.assertOrder(body(service, "requireFresh"), "if (!node.refresh()) throw", "if (NodeTree.secret(node)) throw")
        self.assertIn("NodeTree.showsSecret(it)", body(service, "requireCapturable"))
        tree = source("NodeTree.kt")
        self.assertOrder(body(tree, "showsSecret"), "anySecret(", "it.isVisibleToUser || it.isFocused")
        self.assertOrder(body(tree, "secretAt"), "anySecret(", "getBoundsInScreen", "contains(x, y)")
        self.assertOrder(body(tree, "anySecret"), "inherited || masks.protectedField(node)", "masked && matches(node)",
                         "rawChildren(node)", "anySecret(masks, it, masked, matches)")
        self.assertOrder(body(service, "requireClick"), "requireFresh(node)", "NodeTree.namesAround(node)")
        self.assertOrder(body(service, "clickNode"), "requireClick(app, node)", "requireClick(app, n)", "performAction(")

    def test_keyboard_and_paste_do_not_fill_in_a_password(self):
        service = source("MimicService.kt")
        self.assertOrder(body(service, "requireGesture"), "NodeTree.secretAt(root, x1, y1)", "NodeTree.secretAt(last, x2, y2)",
                         "TYPE_INPUT_METHOD &&", "if ((onKeyboard || pastes) && typesPassword(roots)) throw")
        # a click on a node needs no gesture, and gets the same checks.
        self.assertOrder(body(service, "requireClick"), "requireFresh(node)", "TYPE_INPUT_METHOD && it.id == node.windowId",
                         "if ((onKeyboard || isPaste(names)) && typesPassword(roots)) throw")
        # nothing known about the focus counts as a password field having it, if there is one.
        types = body(service, "typesPassword")
        self.assertOrder(types, "FOCUS_INPUT", "if (focused.any { !it.refresh() || NodeTree.secret(it) }) return true",
                         "focused.none { it.isEditable } && roots.any { NodeTree.showsSecret(it) }")
        self.assertIn("android.R.string.paste", body(service, "isPaste"))


class ViewSpeedTest(unittest.TestCase):
    assertOrder = DurableChangesTest.assertOrder

    def test_preorder_short_circuit_uses_masked_walk(self):
        tree = source("NodeTree.kt")
        first = body(tree, "firstMatch")
        self.assertIn("walk(masks(it), it, cfg, 0) { true }", first)
        self.assertNotRegex(first, r"collect|render|rawChildren")
        walk = body(tree, "walk")
        self.assertOrder(walk, "selected(masks, node, cfg) && stop(node)) return node",
                         "cfg.maxDepth < 0 || depth < cfg.maxDepth", "children(masks, node)",
                         "walk(masks, child, cfg, depth + 1, stop)?.let { return it }")
        self.assertIn("for (child in children(masks, node))", walk)
        self.assertIn("else masks.rawChildren(node).asSequence()", body(tree, "children"))
        self.assertIn("(0 until node.childCount).asSequence().mapNotNull { node.getChild(it) }",
                      body(tree, "rawChildren"))
        self.assertNotRegex(walk, r"isVisibleToUser|rawChildren")
        self.assertIn("val pattern: Regex? by lazy", tree)
        self.assertIn("runCatching { Regex(it) }.getOrNull()", tree)
        query = body(tree, "matchesQuery")
        self.assertNotIn("Regex(", query)
        self.assertIn("cfg.pattern?.containsMatchIn(hay) == true", query)

    def test_one_selection_per_poll_and_empty_rows(self):
        commands = source("Commands.kt")
        for name in ("waitFor", "scrollFor"):
            poll = commands.split(f"fun {name}(", 1)[1].split("\n    }\n", 1)[0]
            self.assertOrder(poll, "ViewConfig.from(get)", "while (true)", "service.activeRoot(app)",
                             "NodeTree.renderMatches(root, cfg)?.let { return ok(it) }")
            self.assertNotIn("NodeTree.render(", poll)
        self.assertNotIn("firstMatch", body(commands, "waitFor"))
        self.assertOrder(commands.split("fun scrollFor(", 1)[1], 'plusFilter("visible")', "if (armed)",
                         "renderMatches(", "else if (NodeTree.firstMatch(root, cfg) == null)", "armed = true")
        render = body(source("NodeTree.kt"), "renderMatches")
        self.assertOrder(render, "val masks = masks(root)", "treeJson(masks, root, cfg, 0)",
                         "walk(masks, root, cfg, 0)", "if (rows.isEmpty()) return null", "rows.joinToString")
        self.assertEqual(render.count("walk("), 1)
        self.assertOrder(body(source("NodeTree.kt"), "treeJson"),
                         "treeJson(masks, child, cfg, depth + 1) ?: continue",
                         "(descendants ?: JSONArray()).put(row)",
                         "if (!selected(masks, node, cfg) && descendants == null) return null",
                         '"children" in cfg.jsonFields')

    def test_trace_labels_are_fixed(self):
        trace = source("SpeedTrace.kt")
        self.assertOrder(trace, "if (!BuildConfig.DEBUG) return block()", "Trace.beginSection(stage.name)",
                         "finally", "Trace.endSection()")
        self.assertNotRegex(trace, r"Log\.|println|String|query|token")
        for name in ("Commands.kt", "Mcp.kt", "NodeTree.kt"):
            self.assertNotRegex(source(name), r"Trace\.|measured\((?!Stage\.[A-Z_]+\))")

    def test_cli_poll_view_options(self):
        cli = (pathlib.Path(__file__).resolve().parents[1] / "cli/mimic").read_text()
        for name, args, expected in (
            ("wait", ["target"], ["WAIT"]),
            ("scroll", ["down", "target"], ["SCROLL", "direction", "down"]),
        ):
            command = cli.split(f"cmd_{name}() {{", 1)[1].split("\n}", 1)[0]
            script = r'''need_token() { :; }
send() { printf "%s\n" "$@"; }
''' + command
            result = subprocess.run(["sh", "-ec", script, name, *args, "--fields", "center,label",
                                     "--max-depth", "0", "--format", "compact"],
                                    check=True, capture_output=True, text=True)
            self.assertEqual(result.stdout.splitlines(), expected + [
                "query", "target", "format", "compact", "fields", "center,label", "max_depth", "0"])

    def test_shared_view_controls(self):
        catalog = source("Mcp.kt")
        for name in ("dump", "find", "wait", "scroll"):
            tool = catalog.split(f'tool("mimic_{name}",', 1)[1].split('tool("', 1)[0]
            for prop in ('"format" to FORMAT', '"fields" to FIELDS', '"max_depth" to DEPTH', "format=compact",
                         "Include label for interactive rows named by child text"):
                self.assertIn(prop, tool, name)
        for key in ("FORMAT", "FIELDS", "MAX_DEPTH"):
            self.assertIn(f"get(Extras.{key})", source("NodeTree.kt").split("fun from(", 1)[1].split("object NodeTree", 1)[0])
        self.assertIn("req.query[k] ?: if (args.has(k)", source("HostService.kt"))
        self.assertIn("intent.getStringExtra(k)", source("CommandReceiver.kt"))


class McpContractTest(unittest.TestCase):
    assertOrder = DurableChangesTest.assertOrder

    def test_transport_after_auth(self):
        host = source("HostService.kt")
        self.assertOrder(body(host, "route"), "TokenStore.find(", "Limits.allowClient(", "401 Unauthorized",
                         "Limits.enter(", "command(req,", "Limits.leave(")
        self.assertOrder(body(host, "command"), 'req.path == "/mcp"', "Surface.MCP", "forClient(",
                         "Mcp.handle(", "respond(client, status, body, permit)")
        self.assertIn("fun token(): String? = headers[Host.TOKEN_HEADER]", host)
        self.assertIn("Allow: POST", host)
        mcp = source("Mcp.kt")
        self.assertOrder(mcp, '"origin" in headers', '"mcp-protocol-version"', "400 Bad Request",
                         "405 Method Not Allowed", "415 Unsupported Media Type", "406 Not Acceptable", "mcpJson(body)")
        self.assertNotIn("mcp-session-id", mcp.lower())

    def test_envelope_before_dispatch(self):
        mcp = source("Mcp.kt")
        self.assertOrder(mcp, "mcpJson(body)", "-32700", "-32600", 'req.opt("jsonrpc") != "2.0"',
                         'if (!req.has("id")) return', '"202 Accepted" to ""', "id !is String", "id !is Long",
                         "-32602", "when (method)", '"ping" -> JSONObject()', '"tools/list"', '"tools/call" ->',
                         "!validArguments(", "callTool(ctx,", "-32603", "-32601")
        self.assertIn('.put("protocolVersion", Host.MCP_PROTOCOL)', mcp)
        self.assertIn('const val MCP_PROTOCOL = "2025-06-18"', source("Protocol.kt"))
        self.assertOrder(mcp, "Commands.runGuarded(", "toolResult(text, isError = !result.ok)")
        self.assertEqual(mcp.count("Commands.runGuarded("), 1)
        parser = source("McpJson.kt")
        for guard in ("JsonToken.END_DOCUMENT", "depth <= 64", "!obj.has(key)", "it.isFinite()"):
            self.assertIn(guard, parser)


class AuditTest(unittest.TestCase):
    def test_live_audit_lifecycle(self):
        ui = source("MainActivity.kt")
        self.assertIn("observeAudit()", body(ui, "onResume"))
        self.assertIn("observeAudit()", body(ui, "onPause"))
        observe = body(ui, "observeAudit")
        self.assertIn("!resumed || !auditShown", observe)
        self.assertIn("auditRefresh?.close()", observe)
        self.assertIn("ticker.removeCallbacks(readAudit)", observe)
        self.assertLess(observe.index("observers.add(refresh)"), observe.index("refreshAudit(refresh)"))
        read = body(ui, "refreshAudit")
        self.assertIn("Sessions.summary()", read)
        self.assertIn("if (auditRefresh === refresh)", read)
        self.assertIn("AuditChanges.changed()", body(source("AuditLog.kt"), "write"))
        self.assertIn("AuditChanges.changed()", body(source("Sessions.kt"), "admit"))

    assertOrder = DurableChangesTest.assertOrder

    def test_command_is_logged_before_it_runs_or_does_not_run(self):
        commands = source("Commands.kt")
        # what is logged takes a while, so the decision is made again after it.
        guarded = commands.split("fun runGuarded(", 1)[1].split("\n    }\n", 1)[0]
        self.assertOrder(guarded, "permit.commit {", "return follow(initial) {",
                         "if (entry.log(AuditLog.ALLOWED)) follow(decide(), admitted) else fail(AuditLog.ERROR)",
                         "catch (e: Access.Revoked)", "entry.log(AuditLog.REVOKED)", "throw e")
        # writing may take until it is too late, so the clock is looked at right before each
        # command starts, whichever it is.
        self.assertRegex(guarded, r"val inTime = \{ start: \(\) -> Result ->\n\s+if \(SystemClock\.uptimeMillis\(\) < endBy\) \{\n"
                                  r"\s+start\(\)\.also \{ if \(it\.late\) entry\.expired\(\) \}\n\s+\} else \{\n\s+entry\.expired\(\)\n\s+fail\(LATE_ERROR\)\n")
        self.assertOrder(guarded, "val command = {", "KeepAwake.begin(", "Sessions.guarded(stillAllowed)", "if (launch != null) start(", "finally {", "KeepAwake.finish(ticket, succeeded)")
        self.assertIn("val admitted = { inTime(command) }\n", guarded)
        self.assertIn("return inTime { run(ctx, action, get).also {", guarded)
        # what is no command does not run, and is on record.
        self.assertRegex(guarded, r"if \(action != Cmd\.STATUS\) \{\n\s+entry\.log\(AuditLog\.INVALID\)\n\s+return fail\(")
        mcp = source("Mcp.kt")
        self.assertIn("val action = name?.let { TOOL_ACTION[it] } ?: NO_ACTION\n", mcp)
        self.assertOrder(mcp, "?: NO_ACTION", "!validArguments(name, args)", "Commands.invalidCall(",
                         'rpcError(id, -32602, "unknown tool")', "Commands.runGuarded(ctx, action,")
        self.assertOrder(body(commands, "invalidCall"), "permit.check()", "AuditLog.Command(", ".log(AuditLog.INVALID)")
        self.assertOrder(body(commands, "ask"), "if (!entry.log(AuditLog.APPROVED, outcome.scope)) return fail(AuditLog.ERROR)",
                         "val inTime = permit.commit {", "val result = command()")
        # refusals are logged too, and do not depend on it.
        for outcome in ("EXEMPT", "INVALID", "DENIED", "REVOKED", "NO_ANSWER", "NOT_ASKED"):
            self.assertRegex(commands, rf"\n\s+entry\.log\(AuditLog\.{outcome}\)\n", outcome)
        self.assertEqual(commands.count("entry.refused(e)"), 4)

    def test_approval_that_is_too_late_is_not_remembered(self):
        # the commit looks at the clock, and the command may still find that a gesture does not fit.
        ask = body(source("Commands.kt"), "ask")
        self.assertOrder(ask[ask.index("val inTime = permit.commit {"):], "val inTime = permit.commit {", "!stands()", "!permit.sessionCurrent()",
                         "SystemClock.uptimeMillis() < endBy", "if (!inTime)", "entry.expired()",
                         "return fail(LATE_ERROR)", "val result = command()", "if (result.late) entry.expired()",
                         "if (result.ok && !result.late && grant != null)", "permit.check()\n                Sessions.save(")
        self.assertEqual(ask.count("Sessions.save("), 1)
        self.assertNotIn("Permissions.remember(", ask)
        # what is withdrawn is neither saved later nor listed as failed.
        self.assertIn("answer.approval?.let { Storage.withdraw(it) }", body(source("Permissions.kt"), "withdraw"))
        withdraw = body(source("Storage.kt"), "withdraw")
        self.assertIn("Access.exclusive { waiting.remove(offer) }", withdraw)
        self.assertNotIn("failed", withdraw)

    def test_only_a_command_that_did_nothing_counts_as_late(self):
        commands, service = source("Commands.kt"), source("MimicService.kt")
        # of its own kind, before it would pass for bad arguments.
        self.assertOrder(body(commands, "run"), "catch (e: MimicService.OutOfTime)", "late = true",
                         "catch (e: RuntimeException)")
        # a scroll that has moved is not late, and neither is any other failure.
        self.assertIn("late = i == 0,", body(commands, "scrollSteps"))
        self.assertIn("late = steps == 0,", commands)
        self.assertEqual(len(re.findall(r"\blate = ", commands)), 3)
        # the timeout is cut to the same window, so it must not get in first and hide that.
        self.assertOrder(commands, "if (steps == 0 && !MimicService.scrollFits(endBy)) return outOfTime()",
                         "if (steps >= maxSteps || System.currentTimeMillis() >= deadline)")
        self.assertRegex(service, r"fun scrollFits\(endBy: Long\): Boolean = SystemClock\.uptimeMillis\(\) \+\n"
                                  r"\s+Defaults\.SCROLL_DURATION_MS \+ Defaults\.SCROLL_HOLD_MS \+ "
                                  r"Defaults\.GESTURE_MARGIN_MS <= endBy\n")
        # nothing is dispatched before the last checks, and so before the last look at the time.
        for name in ("swipe", "dragHold"):
            self.assertNotIn("dispatchSync(", body(service, name).split("requireSteady(", 1)[0])

    def test_change_that_is_missing_is_counted_once_over_restarts(self):
        chain, log, notes = source("AuditChain.kt"), source("AuditLog.kt"), source("AuditNotes.kt")
        missed = body(chain, "missedChange")
        # its id gets to disk in the same write as the count, and is looked for before that.
        self.assertOrder(missed, "if (id in n.counted) return", "if (crowded && !fresh) return", "note(n.copy(",
                         "events = n.all.events + 1", "counted = if (room) counted + id else counted")
        self.assertEqual(missed.count("note("), 1)
        self.assertIn('.put("counted", notes.counted.joinToString(" "))', notes)
        self.assertIn("o.getString(\"counted\").split(' ')", notes)
        # they fit into a slot, with 1 KiB for the rest.
        slot = int(re.search(r"SLOT_BYTES = (\d+)", notes).group(1))
        most = int(re.search(r"MAX_COUNTED = (\d+)", chain).group(1))
        chars = 2 * int(re.search(r"ID_BYTES = (\d+)", log).group(1))
        self.assertLessEqual(most * (chars + 1) + 1024, slot)
        # both ways to count a change go there, and nothing in memory stands in for it.
        self.assertIn("missed(ctx, c, System.currentTimeMillis(), fresh = false)", body(log, "settle"))
        self.assertIn("if (change != null) missed(ctx, change, entry.at, fresh = true)", body(log, "write"))
        self.assertEqual(log.count(".missedChange("), 1)
        self.assertEqual(log.count("log.missed("), 1)
        self.assertNotIn("counted", log)
        # an id is let go only if it is known what all of the journals have.
        self.assertIn("if (unread.isEmpty()) tried.filter { !it.logged }.map { it.id }.toSet() else null", log)
        self.assertIn("if (open == null) n.counted else n.counted.filter { it in open }", missed)
        self.assertIn("if (allRetired) emptyList() else lost.counted", body(chain, "clear"))

    def test_exports_are_limited_before_anything_is_copied(self):
        export, ui = source("AuditExport.kt"), source("MainActivity.kt")
        # no line, and no more threads than that: whatever comes on top is rejected.
        self.assertIn("ThreadPoolExecutor(0, MAX_EXPORTS, 10L, TimeUnit.SECONDS, SynchronousQueue<Runnable>())", export)
        self.assertLessEqual(int(re.search(r"MAX_EXPORTS = (\d+)", export).group(1)), 2)
        # the copy is made by the thread that has the place, and before the file is opened.
        self.assertOrder(body(export, "start"), "threads.execute {", "AuditLog.export(ctx)", "open()",
                         "catch (_: RejectedExecutionException) {\n        false\n")
        # the user is told, before a file is made if possible.
        self.assertOrder(body(ui, "chooseExport"), "if (AuditExport.busy()) return tellExportsBusy()", "startActivityForResult(")
        self.assertIn("if (!started) tellExportsBusy()", body(ui, "onActivityResult"))
        self.assertIn("R.string.audit_export_busy", body(ui, "tellExportsBusy"))
        # there is no other pool without a limit anywhere.
        for path in SRC.glob("*.kt"):
            self.assertNotIn("newCachedThreadPool", source(path.name), path.name)

    def test_denial_never_creates_a_grant(self):
        ask = body(source("Commands.kt"), "ask")
        denial = ask.split("if (!outcome.allowed) {\n", 1)[1].split("\n            }\n", 1)[0]
        self.assertNotIn("Sessions.save(", denial)
        self.assertOrder(denial,
                         "entry.log(AuditLog.USER_DENIED, outcome.scope)", "return denied(ctx, cls, target)")
        # and nothing else waits between the answer and that.
        between = ask.split("if (outcome == null) {", 1)[1].split("if (!outcome.allowed) {", 1)[0].split("}\n", 1)[1]
        self.assertNotRegex(between, r"entry\.|permit\.|service\.")
        self.assertEqual(ask.count("USER_DENIED"), 1)

    def test_entry_is_synced_before_it_counts(self):
        chain = source("AuditChain.kt")
        self.assertOrder(body(chain, "append"), "damage?.let { throw Damaged(it) }",
                         "FileOutputStream(fileOf(chain, segment), true)", "it.write(bytes)", "it.fd.sync()", "end = at")
        # the file is as long as it should be: looked at before another takes its place, and
        # again right before it is written to.
        self.assertIn("if (file.length() != size) throw Damaged(", body(chain, "requireLength"))
        self.assertRegex(body(chain, "append"), r"(?s)throw Damaged\(it\) \}\s+requireLength\(\)\n\s+"
                                                r"if \(size >= segmentBytes\) rotate\(\)\n\s+requireRoom\(\)\n"
                                                r".*\brequireLength\(\)\n\s+try \{")
        self.assertEqual(len(re.findall(r"(?<!fun )\brotate\(\)", chain)), 1)
        self.assertOrder(body(chain, "create"), "FileOutputStream(made)", "it.write(bytes)", "it.fd.sync()",
                         "Os.rename(made.path,", "end = at", "sync(dir)", "opened = true")
        # the new segment, which says what is dropped, comes before anything is deleted.
        self.assertOrder(body(chain, "rotate"), ">= MAX_UNDELETED) throw", "create(chain, segment + 1,",
                         "undeleted = sweep(")
        self.assertOrder(body(chain, "clear"), "begin(", "CLEARED", "if (!note(AuditNotes(all = lost.all, told = lost.all, ",
                         'throw IOException("could not save the notes")',
                         "undeleted = sweep(", "if (undeleted > 0) throw")
        # whether a file is really gone is looked at in the one place that deletes any.
        self.assertEqual(chain.count(".delete()"), 1)
        self.assertIn("private val delete: (File) -> Boolean = { it.delete() },\n", chain)
        self.assertEqual(len(re.findall(r"\bdelete\(it\.file\)", chain)), 1)
        self.assertIn("!delete(it.file) && it.file.exists()", body(chain, "sweep"))
        self.assertNotIn("delete =", source("AuditLog.kt"))
        # each hash is made from the one before it.
        self.assertIn('"${at.hash}\\n$json".toByteArray(', body(chain, "next"))
        self.assertIn('MessageDigest.getInstance("SHA-256")', body(chain, "next"))
        # one that did not get there, or not in time, is not taken for written.
        log = source("AuditLog.kt")
        command = log.split("class Command(", 1)[1].split("\n    }\n", 1)[0]
        self.assertOrder(command, "writer.submit(", "minOf(endBy, SystemClock.uptimeMillis() + WAIT_MS)",
                         "catch (_: TimeoutException)", "if (outcome in ADMISSIONS) expired()\n                false\n")
        self.assertOrder(body(log, "write"), "log.append(listOf(entry))", "return true", "catch (_: Exception)",
                         "log.missed(admission, entry.at)", "return false")
        self.assertIn("task.get(maxOf(0L, by - SystemClock.uptimeMillis()), TimeUnit.MILLISECONDS)", body(log, "await"))

    def test_files_that_cannot_be_deleted_are_limited_everywhere(self):
        chain = source("AuditChain.kt")
        # whoever makes a file asks first, and an entry in one that is there does too.
        self.assertOrder(body(chain, "rotate"), ">= MAX_UNDELETED) throw", "create(")
        self.assertOrder(body(chain, "clear"), "if (leftovers() >= MAX_UNDELETED) throw", "begin(")
        self.assertOrder(body(chain, "requireRoom"), "if (undeleted < MAX_UNDELETED) return",
                         "undeleted = sweep(segments(), chain, oldest)", "if (undeleted >= MAX_UNDELETED) throw")
        # they are tried again there, or a full log could never be cleared.
        self.assertIn("return sweep(all, last.chain, first)", body(chain, "leftovers"))
        self.assertEqual(len(re.findall(r"(?<!fun )\bcreate\(", chain)), 2)  # in rotate and begin
        self.assertEqual(len(re.findall(r"(?<!fun )\bbegin\(", chain)), 2)  # in clear, and for the first log

    def test_every_entry_of_a_request_has_its_id(self):
        log = source("AuditLog.kt")
        command = log.split("class Command(", 1)[1].split("\n    }\n", 1)[0]
        self.assertIn("private val request = randomId()\n", command)
        self.assertRegex(command, r'= entry\(\n\s+COMMAND, "request" to request,')
        self.assertEqual(log.count("COMMAND,"), 1)
        self.assertEqual(command.count("compose("), 3)  # the function, log, and expired
        self.assertIn("ByteArray(ID_BYTES).also { rng.nextBytes(it) }", body(log, "randomId"))

    def test_only_what_lets_nothing_through_is_counted_instead_of_written(self):
        log = source("AuditLog.kt")
        self.assertIn("ADMISSIONS = setOf(ALLOWED, APPROVED)\n", log)
        # also what the user could not be asked about: with the service off that takes no user.
        self.assertIn("TALLIED = setOf(EXEMPT, DENIED, BLOCKED, REFUSED, INVALID, NOT_ASKED)\n", log)
        # a decision that follows another entry of its request is always written.
        self.assertOrder(log, "val alone = !logged\n", "logged = true\n",
                         "if (alone && outcome in TALLIED) tally(ctx, key, made)\n                else write(")
        # the first of them is written, and how many tallies there are is limited.
        self.assertOrder(body(log, "tally"), "if (known != null) {", "tallies.size < TALLIES_MAX",
                         "return write(ctx, entry)")

    def test_damage_stays_until_the_log_is_cleared(self):
        chain, notes = source("AuditChain.kt"), source("AuditNotes.kt")
        self.assertOrder(body(chain, "append"), "open()", "notes().damage?.let { throw Damaged(it) }",
                         "catch (e: Damaged) {", "latch(e)", "opened = false")
        self.assertIn("if (problem != null) latch(Damaged(problem))", body(chain, "view"))
        # a log that is whole, but ends elsewhere than this process left it.
        self.assertIn("if (end != NOWHERE && at != end) throw Damaged(", body(chain, "open"))
        self.assertIn("note(n.copy(damage = ", body(chain, "latch"))
        # only clearing starts new notes, and only a later chain makes the damage of one obsolete.
        self.assertEqual(len(re.findall(r"\bnote\(AuditNotes\(", chain)), 1)
        self.assertIn("note(AuditNotes(", body(chain, "clear"))
        self.assertEqual(len(re.findall(r"\bdamage = (?!\(damage\.message)", chain)), 1)
        self.assertIn("damage = if (n.chain < chain) null else n.damage", body(chain, "reconcile"))
        # what is cut off is noted first, and the notes are synced, in turns.
        self.assertOrder(body(chain, "open"), "note(n.copy(all = n.all.copy(cut = ", "truncate(last.file")
        self.assertOrder(body(notes, "write"), "it.seek(number % SLOTS * SLOT_BYTES)", "it.fd.sync()", "turn = number")
        self.assertRegex(notes, r"\?: throw AuditChain\.Damaged\(")

    def test_what_the_log_has_told_of_is_in_the_entry_that_tells_it(self):
        # so it needs no second write to be settled, and a crash after the entry changes nothing.
        chain = source("AuditChain.kt")
        overdue = body(chain, "overdue")
        self.assertOrder(overdue, "Entry(REPAIRED,", "TOLD to n.told.copy(cut = n.all.cut).encode()", "Entry(GAP,",
                         "TOLD to n.all.encode()")
        # each segment begins with it, so it is there also when those entries were dropped.
        self.assertIn("TOLD to told.encode(),\n", body(chain, "create"))
        self.assertIn("before, notes().told, Entry(SEGMENT,", body(chain, "rotate"))
        self.assertIn("lost.all, CLEARED,", body(chain, "clear"))
        # it is read back before anything is noted or written, and the notes cannot take it back.
        self.assertOrder(body(chain, "open"), "check(last, content, head.start)", "reconcile(last.chain, toldIn(content))",
                         "note(", "opened = true")
        self.assertOrder(body(chain, "reconcile"), "val known = n.told.atLeast(told)", "all = n.all.atLeast(known), told = known")
        # losses are only ever added to. (cutBack takes back a doubt that turned out to be none.)
        self.assertNotRegex(chain + source("AuditNotes.kt"), r"\b(commands|events|cut) = 0\b(?!,\n)")
        self.assertEqual(len(re.findall(r"\.(commands|events|uncertain|cut) - 1", chain)), 1)
        self.assertIn("it.all.uncertain - 1", body(chain, "cutBack"))

    def test_dropped_entries_are_not_exported_silently(self):
        chain, log = source("AuditChain.kt"), source("AuditLog.kt")
        # damaged or not, the segments are picked by the same rule.
        view = body(chain, "view")
        self.assertIn("all.filter { it.chain == bounds.chain && it.number >= bounds.oldest }\n", view)
        self.assertIn("undeleted, bounds.exact)", view)
        bounds = body(chain, "boundsOf")
        self.assertOrder(bounds, "if (end != NOWHERE) return Bounds(chain, oldest, true)", "wholeHeadOf(s)",
                         "return Bounds(s.chain, head.oldest, s === newest)", "return Bounds(newest.chain, 1, false)")
        # if it is a guess, both the export and the ui say so.
        self.assertIn("if (view.bounded) log else UNBOUNDED.toByteArray(Charsets.UTF_8) + log", body(log, "export"))
        self.assertIn("!view.bounded) getString(R.string.audit_unbounded)", body(source("MainActivity.kt"), "auditState"))

    def test_access_is_saved_together_with_its_entry(self):
        storage, log = source("Storage.kt"), source("AuditLog.kt")
        # the bytes that the anchor lets count are those that have the journal, and the log is told to
        # forget an older one only once they are safe and nothing else counts.
        write = body(storage, "write")
        self.assertOrder(write, "val content = try {\n", "encode(state, open).also { file.prepare(it) }\n",
                         "val print = printOf(content)\n", "anchor(ctx).expect(possible)\n", "file.land()", "filed = open\n",
                         "synced = sync(file) && pin(ctx, print)\n", "if (synced) tellGone(open)\n")
        for step in ("encode(", "printOf(", ".prepare(", ".land()", "filed = ", "synced = sync(", "tellGone("):
            self.assertEqual(write.count(step), 1, step)
        self.assertNotRegex(write, r"AuditLog\.(?!Change\b)")
        # that, and rewrite, which finds the file safe already, are the only ones to say so.
        self.assertEqual(len(re.findall(r"(?<!fun )\btellGone\(", storage)), 2)
        self.assertEqual(storage.count("AuditLog.forgotten("), 1)
        self.assertIn("AuditLog.forgotten(AuditLog.Journal.CLIENTS, gone)", body(storage, "tellGone"))
        self.assertIn(".put(KEY_JOURNAL, AuditLog.encode(open))", body(storage, "encode"))
        self.assertOrder(body(storage, "find"), "decode(found)", "filed = decodeJournal(found)")
        self.assertIn("if (found != null || oldFormat) AuditLog.recover(ctx, AuditLog.Journal.CLIENTS, filed)",
                      body(storage, "read"))
        # what takes access away is in it too, and the state and its journal are read together.
        self.assertOrder(body(storage, "take"), "inForce = next", "journal = unlogged() + changes")
        self.assertIn("journal.filterNot { it.done }", body(storage, "unlogged"))
        for name in ("flush", "rewrite"):
            self.assertIn("val (now, open) = Access.exclusive { Pair(state(ctx), unlogged()) }", body(storage, name))
        # it is dropped only once it is in the log, if it never came into force, or if the log it
        # belongs to was cleared.
        self.assertIn("if (write(ctx, c.entry(), change = c)) account(c)", body(log, "changed"))
        self.assertOrder(body(log, "account"), "c.logged = true", "c.done = true")
        self.assertIn("if (c.mark in there || c.retired in there) account(c)", body(log, "lookUp"))
        # changed, settle, lookUp, and clear.
        self.assertEqual(len(re.findall(r"(?<!fun )\baccount\(", log)), 4)
        self.assertEqual(len(re.findall(r"\.done = true", storage + log)), 2)
        self.assertIn("if (wanted) AuditLog.changed(ctx, changes) else for (c in changes) c.done = true",
                      body(storage, "tryGive"))

    def test_recovery_goes_on_until_each_change_is_accounted_for(self):
        log = source("AuditLog.kt")
        self.assertOrder(body(log, "recover"), "pending.addAll(changes)", "settle(ctx)", "tell()")
        # one leaves only once the log has it, whoever has looked it up. clearing retires them all.
        self.assertOrder(body(log, "settle"), "lookUp(ctx)", "if (!c.logged) {", "chainOf(ctx).append(listOf(c.recovered()))",
                         "AuditChanges.changed()",
                         "account(c)", "pending.remove(c)", "catch (_: Exception)",
                         "unsettled = pending.isNotEmpty()", "return !unsettled")
        self.assertNotIn("pending", body(log, "lookUp"))
        self.assertEqual(log.count("pending.remove"), 1)
        self.assertEqual(log.count("pending.clear()"), 1)
        self.assertOrder(body(log, "clear"), "clear(tried.map { it.retired }, allRetired = unread.isEmpty())", "pending.clear()")
        # it is tried again before each entry, and no command is let through until it has worked.
        self.assertOrder(body(log, "write"), "val settled = settle(ctx)", "if (admission && !settled) throw",
                         "log.append(listOf(entry))", "finally {", "tell()")
        # the user is told, also if the service that does that comes later than the failure.
        self.assertOrder(body(log, "tell"), "failing = unwritten || unsettled", "if (!told && service != null) {",
                         "service.tellAuditProblem()", "told = true")

    def test_no_save_waits_for_the_log(self):
        # the ui saves one change after the other: whatever waits there, a revocation waits for.
        storage, log = source("Storage.kt"), source("AuditLog.kt")
        for name in ("save", "give", "tryGive", "take", "flush", "rewrite", "write", "retry", "load", "read"):
            self.assertNotRegex(body(storage, name), r"AuditLog\.(await\w*|view|export|clear|settle)\b", name)
        # nor does anything else there, whatever it is called, but for the one below.
        self.assertNotRegex(storage.replace(body(storage, "forgetSoon"), ""),
                            r"AuditLog\.(await\w*|view|export|clear|settle)\b")
        # the log's settle is its own. the one in Storage is about the anchor, and has no part in the log.
        self.assertIn("private fun settle(ctx: Context): Boolean {", log)
        self.assertEqual(re.findall(r"\S*\bsettle\b.*", storage),
                         ["settle(ctx: Context, anchored: List<String>?, print: String): Boolean {"]
                         + ["settle(ctx, anchored, print)"] * 2)
        self.assertNotIn("AuditLog", body(storage, "settle"))
        self.assertNotRegex(body(log, "settle"), r"onWriter|\bawait\(|\.get\(")
        # what an offer does once it is saved comes before the next save, so it only hands over the time.
        for name in ("accept", "saveSoon"):
            self.assertNotRegex(body(source("WallClock.kt"), name), r"AuditLog|\bawait\w*\(|\.(submit|get)\(", name)
        # the one place that does wait has a thread of its own.
        self.assertEqual(storage.count("AuditLog.awaitIdle()"), 1)
        self.assertRegex(body(storage, "forgetSoon"), r"(?s)Runnable \{.*AuditLog\.awaitIdle\(\).*Thread\(forget, ")
        for path in SRC.glob("*.kt"):
            if path.name != "Storage.kt":
                self.assertNotIn("AuditLog.awaitIdle", source(path.name), path.name)
        for name in ("post", "changed", "recover", "overruled", "forgotten"):
            self.assertNotRegex(body(log, name), r"onWriter|\bawait\(|\.get\(", name)

    def test_a_switch_is_saved_together_with_its_entry(self):
        state, storage = source("AppState.kt"), source("Storage.kt")
        # one edit has both: android writes all of a preference file or nothing.
        record = body(state, "record")
        self.assertOrder(record, "check(Access.held())", "AuditLog.change(kind, *fields)", "val editor = prefs(ctx).edit()",
                         "editor.edit()", "editor.putString(KEY_JOURNAL, AuditLog.encode(open).toString()).apply()",
                         "AuditLog.changed(ctx, listOf(made))")
        self.assertEqual(record.count("prefs(ctx).edit()"), 1)
        for name, change in (
            ("set", r'record\(ctx, "surface", .*"on" to value\) \{\n\s+putBoolean\(key\(surface\), value\)\n'),
            ("setRequireApproval", r'record\(ctx, "require_approval", "on" to value\) \{ putBoolean\(KEY_APPROVAL, value\) \}'),
            ("setBindAddress", r'record\(ctx, "bind_address", "address" to address\) \{ putString\(KEY_BIND, address\) \}'),
            ("setAllSurfaces", r'record\(ctx, "kill_switch", "surfaces_on" to false\) \{ putString\(KEY_KILL, snap\) \}'),
        ):
            self.assertRegex(body(state, name), change, name)
        self.assertIn('record(ctx, "kill_switch", "surfaces_on" to true)', body(state, "setAllSurfaces"))
        # nothing else edits them: besides record there are boot and keep-awake, which give no access,
        # and the two edits that take what is done out of the journal.
        self.assertIn('putBoolean("keep_awake", value)', body(state, "setKeepAwake"))
        self.assertEqual(state.count(".edit()"), 6)  # with record's call of the edit it is given
        self.assertEqual(body(state, "forgetLogged").count(".edit()"), 2)
        self.assertIn("putBoolean(KEY_BOOT, value)", state)
        # what is missing in the log is found at the next start, before that is on record.
        self.assertOrder(body(state, "unlogged"), "journal ?: run {", "val found = saved(ctx)",
                         "AuditLog.recover(ctx, AuditLog.Journal.SWITCHES, found ?: emptyList())")
        self.assertOrder(body(storage, "load"), "AppState.recover(ctx)", "AuditLog.started(")

    def test_damaged_switch_journal_is_not_taken_for_an_empty_one(self):
        state = source("AppState.kt")
        # neither what is not json, nor another type of preference.
        self.assertRegex(body(state, "saved"), r"catch \(_: JSONException\) \{\n\s+null\n\s+\} "
                                               r"catch \(_: ClassCastException\) \{\n\s+null\n")
        self.assertOrder(body(state, "unlogged"), "damaged = found == null", '"journal_unreadable"',
                         "AuditLog.changed(ctx, notice)")
        # it counts as damaged until its replacement is on disk, and clearing fails until then.
        self.assertOrder(body(state, "forgetLogged"), "if (left.size < all.size || damaged || ", "putString(KEY_JOURNAL,",
                         "if (!prefs(ctx).edit().commit()) return false", "damaged = false")
        self.assertEqual(len(re.findall(r"\bdamaged = false", state)), 2)  # there, and at the start

    def test_cleared_entries_cannot_come_back_from_a_journal(self):
        chain, log, storage = source("AuditChain.kt"), source("AuditLog.kt"), source("Storage.kt")
        # the journals are read first, the new log names what was in them, and then it is taken out.
        self.assertOrder(body(log, "clear"), "Storage.afterRecovery(ctx) {", "writer.submit(Callable<Unit> {",
                         "clear(tried.map { it.retired }, ", "for (c in tried) account(c)", "await(clearing,",
                         "val gone = Storage.forgetLogged(ctx)", "if (!complete || !gone) throw")
        # in the entry that the new log begins with, so there is none without it.
        self.assertRegex(body(chain, "clear"), r'(?s)begin\(.*CLEARED, listOf\(.*"retired" to JSONArray\(retired\),\n\s+\)\)')
        for name in ("changed", "recover", "overruled"):
            self.assertRegex(body(log, name), r"tried\.add(All)?\(", name)
        self.assertIn("if (!wanted) AuditLog.overruled(changes)", body(storage, "tryGive"))
        self.assertOrder(body(storage, "forgetLogged"), "rewrite(ctx)", "AppState.forgetLogged(ctx)",
                         "return gone && switchesGone")
        self.assertIn("if (!prefs(ctx).edit().commit()) return false\n", body(source("AppState.kt"), "forgetLogged"))
        # a label cannot pass for such a name: it has no colon.
        self.assertIn('retired = "change:$id"', log)
        self.assertIn('it in " ._-@"', body(log, "label"))

    def test_log_has_the_journals_before_it_is_cleared_or_used(self):
        log, storage = source("AuditLog.kt"), source("Storage.kt")
        # both are handed over before the clients are in force, so before any command.
        self.assertOrder(body(storage, "load"), "synchronized(saving) {", "AppState.recover(ctx); read(ctx); note()")
        self.assertOrder(body(storage, "read"), "Access.exclusive {", "AuditLog.recover(", "inForce = found ?: EMPTY")
        self.assertEqual(len(re.findall(r"AuditLog\.recover\(", storage)), 1)
        # clearing comes after them in the writer's line: whoever reads the file has `saving`.
        self.assertOrder(body(storage, "afterRecovery"), "load(ctx)", "AppState.recover(ctx)",
                         "synchronized(saving) { Pair(submit(), !unreadable || oldFormat) }")
        self.assertEqual(log.count("Storage.afterRecovery("), 1)
        # and saves wait behind that, so nothing waits for the writer in it.
        submitted = body(log, "clear").split("Storage.afterRecovery(", 1)[1].split("\n        }\n", 1)[0]
        self.assertNotRegex(submitted, r"onWriter|\bawait\(|\.get\(")

    def test_what_a_journal_may_still_have_outlasts_rotation(self):
        chain, log = source("AuditChain.kt"), source("AuditLog.kt")
        storage, state = source("Storage.kt"), source("AppState.kt")
        # the new segment names it, and is on disk before the old ones are deleted.
        self.assertOrder(body(chain, "rotate"), "val texts = keep()", "if (texts == null) oldest else maxOf(",
                         '"kept" to JSONArray(texts)', "create(chain, segment + 1, end, first, before,",
                         "undeleted = sweep(")
        self.assertIn("DIR), keep = { kept(ctx) }).also { chain = it }", log)
        self.assertOrder(body(log, "kept"), "lookUp(ctx)",
                         "if (unread.isEmpty()) tried.filter { it.logged }.map { it.retired } else null")
        # it is forgotten only once the journal is safely on disk without it, and it is done, so
        # that no later journal has it.
        self.assertIn("if (synced) tellGone(open)", body(storage, "write"))
        self.assertOrder(body(storage, "rewrite"), "if (onDisk != null && synced && filed.none { it.done }) {",
                         "tellGone(filed)", "== Written.LANDED && synced")
        self.assertIn("owed.filter { it.done && it !in open }", body(storage, "tellGone"))
        self.assertOrder(body(state, "forgetLogged"), "owed.filter { it.done && it !in left }", ".commit()) return false",
                         "AuditLog.forgotten(AuditLog.Journal.SWITCHES, gone)")
        for name, code in (("take", storage), ("tryGive", storage), ("read", storage), ("record", state), ("unlogged", state)):
            self.assertRegex(body(code, name), r"owed\.add(All)?\(", name)
        self.assertEqual(len(re.findall(r"AuditLog\.forgotten\(", storage + state)), 2)

    def test_the_ui_does_not_say_that_no_command_runs(self):
        # status does, whatever is wrong with the log.
        strings = (SRC.parents[3] / "res/values/strings.xml").read_text(encoding="utf-8")
        said = dict(re.findall(r'<string name="(audit_\w+)">(.*?)</string>', strings))
        for name in ("audit_damaged", "audit_unreadable", "audit_failing", "audit_undeleted", "audit_problem_toast"):
            self.assertIn("every command but status", said[name], name)
        for name, text in said.items():
            self.assertNotRegex(text, r"no command|refuses commands|commands are refused", name)

    def test_changes_are_logged_as_they_come_into_force(self):
        storage = source("Storage.kt")
        self.assertOrder(body(storage, "take"), "inForce = next", "AuditLog.changes(before, next)",
                         "AuditLog.changed(ctx, changes)")
        self.assertOrder(body(storage, "tryGive"), "if (wanted) inForce = ", "if (wanted) AuditLog.changed(ctx, changes)")
        tokens = source("TokenStore.kt")
        self.assertIn('"pairing_refused"', body(tokens, "redeemNow"))
        self.assertOrder(body(tokens, "startPairing"), 'close(ctx, "replaced")', "pending = opened", '"pairing_opened"',
                         'if (pending === opened) close(ctx, "expired")')
        # there is no way to end a pairing window without saying why.
        self.assertEqual(len(re.findall(r"\bpending = null", tokens)), 1)
        self.assertOrder(body(tokens, "close"), "pending = null", '"pairing_closed", "why" to why')
        for why in ("replaced", "expired", "attempts_used_up", "code_used"):
            self.assertIn(f'close(ctx, "{why}")', tokens)
        self.assertOrder(body(tokens, "cancelPairing"), "check(Access.held())", "pairingEpoch = Any()", "close(it.context, why)")
        self.assertIn('if (rolledBack) TokenStore.cancelPairing("clock")', body(source("WallClock.kt"), "behind"))
        # whoever has the access lock may post, so that must not wait, and the writer must not
        # want that lock.
        log = source("AuditLog.kt")
        self.assertNotIn("onWriter", body(log, "post"))
        # clear is called by the ui's own thread, and does what waits outside of the writer's part.
        clear = body(log, "clear")
        self.assertNotRegex(log.replace(clear, "") + source("AuditChain.kt"),
                            r"Access\.(exclusive|revoking)|Storage\.(state|save|load|forgetLogged|afterRecovery)\("
                            r"|AppState\.forgetLogged")
        self.assertNotRegex(clear.split("Callable<Unit> {", 1)[1].split("\n            })\n", 1)[0], r"Storage\.|Access\.")

    def test_nothing_secret_goes_in(self):
        log = source("AuditLog.kt")
        self.assertNotRegex(log, r"\.token\b|Extras\.|\bcode\b|(?<!task\.)\bget\(")
        # the only way in from a command: no argument, and no result.
        self.assertRegex(log, r"class Command\(\n\s+private val ctx: Context, private val client: TokenStore\.Record, "
                              r"private val via: String, action: String,\n\s+private val endBy: Long,\n\s+\)")
        self.assertIn('if (action in COMMANDS) action else "unknown"', log)
        self.assertIn('Blocklist.isPackage(target))) target else "(invalid)"', body(log, "app"))
        # entries are put together there, or from fixed names and values of the app's own.
        posts = [(path.name, args) for path in SRC.glob("*.kt") if path.name != "AuditLog.kt"
                 for args in re.findall(r"AuditLog\.post\((.*)\)", source(path.name))]
        self.assertIn(("KeepAwake.kt", 'app, "keep_awake", "event" to reason, *fields'), posts)
        self.assertEqual(len(posts), 4)
        posts += [("AppState.kt", args) for args in re.findall(r"(?<!fun )\brecord\((.*?)\)", source("AppState.kt"))]
        self.assertEqual(len(posts), 4 + 5)
        for name, args in posts:
            self.assertNotRegex(args, r"\.token\b|\bcode\b|\blabel\b|\bget\(", name)

    def test_clients_can_neither_read_nor_clear_it(self):
        for path in SRC.glob("*.kt"):
            if path.name not in ("MainActivity.kt", "AuditLog.kt", "AuditExport.kt"):
                self.assertNotRegex(source(path.name), r"AuditLog\.(view|export|clear)\b", path.name)
                self.assertNotIn("AuditExport", source(path.name), path.name)
            if path.name not in ("AuditLog.kt", "AuditChain.kt"):
                self.assertNotRegex(source(path.name), r"\bAuditChain\(", path.name)
        for name in ("Mcp.kt", "HostService.kt", "CommandReceiver.kt", "Protocol.kt"):
            self.assertNotIn("audit", source(name).lower(), name)
        # nor see it on mimic's own screen.
        tree = source("NodeTree.kt")
        self.assertIn("node.viewIdResourceName in AUDIT_IDS", body(tree, "platformSecret"))
        layout = (SRC.parents[3] / "res/layout/activity_main.xml").read_text(encoding="utf-8")
        for name in ("audit_state", "audit_list"):
            self.assertIn(f":id/{name}", tree)
            self.assertIn(f'android:id="@+id/{name}"', layout)
        self.assertIn("window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)", body(source("MainActivity.kt"), "showTab"))

    def test_cleared_only_in_the_ui_with_a_confirmation(self):
        ui = source("MainActivity.kt")
        self.assertEqual(ui.count("AuditLog.clear("), 1)
        self.assertOrder(body(ui, "confirmClearAudit"), "AlertDialog.Builder(this)", "R.string.audit_clear_warning",
                         "setPositiveButton(", "AuditLog.clear(", ".show()")


class TokenLifecycleTest(unittest.TestCase):
    assertOrder = DurableChangesTest.assertOrder

    def test_every_token_has_an_end(self):
        tokens, protocol = source("TokenStore.kt"), source("Protocol.kt")
        self.assertIn("TOKEN_LIFETIME_MS = 30L * 24 * 60 * 60_000\n", protocol)
        self.assertIn("expires = now + Defaults.TOKEN_LIFETIME_MS,", body(tokens, "mint"))
        self.assertOrder(body(tokens, "beginRenew"), "val now = System.currentTimeMillis()\n",
                         "val expires = now + Defaults.TOKEN_LIFETIME_MS\n")
        # one that is saved without an end is damaged, unless the file is from before there were
        # any. then it counts from when the token was made, and never from now.
        decode = body(tokens, "decode")
        self.assertIn('expires = if (dated) o.getLong("expires") else created + Defaults.TOKEN_LIFETIME_MS,', decode)
        self.assertNotIn("currentTimeMillis", decode)
        self.assertIn("dated = !contents.plain)", body(source("Storage.kt"), "decode"))
        # one that is too far away does not count, so the clock cannot be used to get around it.
        self.assertIn("fun expired(nowMs: Long): Boolean = ended || nowMs >= expires\n", tokens)
        self.assertIn("!expired(nowMs) && expires - nowMs <= Defaults.TOKEN_LIFETIME_MS + Defaults.CLOCK_SLACK_MS\n", tokens)

    def test_no_token_counts_while_the_clock_is_behind(self):
        tokens, clock, protocol = source("TokenStore.kt"), source("WallClock.kt"), source("Protocol.kt")
        storage = source("Storage.kt")
        # valid is what every check of a token asks, commits of a request included. the part without
        # the clock is private, so nothing can go by that alone.
        self.assertIn("fun valid(nowMs: Long): Boolean = !WallClock.behind(nowMs) && inTime(nowMs)\n", tokens)
        self.assertIn("private fun inTime(nowMs: Long): Boolean =\n", tokens)
        self.assertEqual(tokens.count("inTime("), 2)
        self.assertEqual(len(re.findall(r"record\.valid\(now\)|it\.valid\(now\)", body(tokens, "current"))), 2)
        # Preserve the original rollback threshold.
        self.assertIn("CLOCK_SLACK_MS = 24L * 60 * 60_000\n", protocol)
        self.assertIn("CLOCK_SAVE_MS = 30 * 60_000L\n", protocol)
        self.assertIn("CLOCK_BACK_MS = CLOCK_SLACK_MS - 2 * CLOCK_SAVE_MS\n", protocol)
        # it goes on by a clock that nobody can set, and never back but for accept.
        behind = body(clock, "observe")
        # what it has got to is saved whether the clock is behind or not, before that is even told: a
        # restart would otherwise know only the time from before the clock was set back.
        self.assertRegex(behind, r"\{\n\s+val elapsed = SystemClock\.elapsedRealtime\(\)\n"
                                 r"\s+val seen = mark\?\.let \{ goneOn\(it, elapsed\) \}\n"
                                 r"\s+if \(seen == null\) \{\n\s+true\n\s+\} else \{\n"
                                 r"\s+if \(now > seen\) mark = Mark\(now, elapsed\)\n"
                                 r"\s+val latest = maxOf\(now, seen\)\n"
                                 r"\s+if \(latest >= due && latest < UNKNOWN\) saveSoon\(latest\)\n"
                                 r"\s+rolledBack = now < seen - Defaults\.CLOCK_BACK_MS\n\s+rolledBack \|\| latest > coveredUntil\n")
        # never more than what can be read again.
        self.assertIn("minOf(UNKNOWN, from.wall + (elapsed - from.elapsed))", clock)
        self.assertIn("check(it in 0..UNKNOWN)", body(clock, "decode"))
        self.assertEqual(len(re.findall(r"\bmark = ", clock)), 3)  # load, behind, and accept
        # it is asked with the access lock held, so it does not wait: only load and the writer use the
        # disk. and it is not written each time, also if writing fails.
        for name in ("behind", "accept", "era", "eraIfRight", "eraIfBehind", "isCurrent", "saveSoon"):
            self.assertNotRegex(body(clock, name),r"\.(read|prepare|land|sync|get)\(|Storage\.|Access\.revoking", name)
        self.assertOrder(body(clock, "saveSoon"), "due = latest + Defaults.CLOCK_SAVE_MS\n", "requestSave()")
        self.assertEqual(len(re.findall(r"(?<!fun )\bsave\(\)", clock)), 2)
        self.assertOrder(body(clock, "save"), "own.prepare(", "own.land()", "own.sync()")
        # one that is damaged is not taken for none, and no client is in force before it is read.
        self.assertOrder(body(clock, "load"), "Settings.Global.BOOT_COUNT", "own.read()?.let { decode(it, boot, elapsed) }",
                         "Mark(maxOf(now, found), elapsed)", "catch (_: Exception) { Mark(UNKNOWN, elapsed) }", "save()")
        self.assertOrder(body(clock, "decode"), 'lines[0] == "clock seen 1"', "wall + COVERAGE",
                         "check(it in 0..currentBoot)", "previousBoot != currentBoot) return minOf(UNKNOWN, wall + COVERAGE + elapsed)",
                         "check(elapsed >= saved)", "goneOn(Mark(wall, saved), elapsed)")
        self.assertOrder(body(clock, "save"), "own.prepare(encode(sample.wall, sample.elapsed))", "own.land()",
                         "own.sync()", "if (era == version) {", "coveredUntil = sample.wall + COVERAGE")
        self.assertIn("COVERAGE = 2 * Defaults.CLOCK_SAVE_MS", clock)
        self.assertOrder(body(storage, "load"), "WallClock.load(ctx)", "read(ctx)")
        self.assertIn("StateFile(ctx.applicationContext.dataDir, NAME)", clock)

    def test_checkpoint_wait_and_retry_are_off_the_access_lock(self):
        clock = source("WallClock.kt")
        self.assertOrder(body(clock, "ensureCoverage"), "Storage.requireWorker()", "Storage.load(ctx)",
                         "if (!needsCheckpoint()) return true", "val task = synchronized(lock)",
                         "requestSave()\n        }", "task.get(1500, TimeUnit.MILLISECONDS)", "return !needsCheckpoint()")
        self.assertIn("check(!Access.held())", body(source("Storage.kt"), "requireWorker"))
        self.assertOrder(body(clock, "save"), "catch (_: Exception)", "retry != null",
                         "retry = writer.schedule(", "requestSave()", "30, TimeUnit.SECONDS")
        self.assertOrder(body(source("MainActivity.kt"), "showNotSaved"),
                         "WallClock.ensureCoverage(applicationContext)", "Storage.retry(applicationContext)")

    def test_only_the_users_word_has_the_clock_count_again(self):
        tokens, storage, ui = source("TokenStore.kt"), source("Storage.kt"), source("MainActivity.kt")
        trust = body(tokens, "beginTrustClock")
        self.assertOrder(trust, "Storage.Problem.UNREADABLE, Storage.Problem.OLD_FORMAT)) return { false }",
                         "WallClock.eraIfBehind(now) ?: return { false }",
                         "val stands = { WallClock.eraIfBehind(System.currentTimeMillis()) == era }",
                         "val saved = {", "Access.exclusive {", 'cancelPairing("clock")', "Access.trustChanged()", "WallClock.accept(era, now)", "again = false, text, stands = stands, saved = saved",
                         "return { Storage.give(ctx, offer) == Storage.Given.SAVED }")
        # every token ends for good: by a mark, since the clock can be set to before any time.
        self.assertIn("s.clients.map { if (it.ended) it else it.copy(expires = minOf(it.expires, now), ended = true) }", trust)
        # only renewing takes that back: the others are here, a new token, and one that is read.
        self.assertEqual(re.findall(r"\bended = (\w+)", tokens), ["false", "true", "false", "dated"])
        self.assertIn("it.copy(expires = expires, ended = false)", body(tokens, "beginRenew"))
        self.assertIn('ended = dated && o.getBoolean("ended"),', body(tokens, "decode"))  # not one that is missing
        self.assertIn('.put("ended", r.ended)', body(tokens, "encode"))
        # nothing else does that: not renewing, not adding a client, and so no client that pairs.
        for path in SRC.glob("*.kt"):
            code = source(path.name)
            self.assertEqual(code.count("WallClock.accept("), 1 if path.name == "TokenStore.kt" else 0, path.name)
            self.assertEqual(len(re.findall(r"\b(?:beginTrustClock|trustClock)\(", code)),
                             {"TokenStore.kt": 3, "MainActivity.kt": 1}.get(path.name, 0), path.name)
        for name in ("beginRenew", "mint"):
            code = body(tokens, name)
            self.assertIn("val era = WallClock.eraIfRight(now) ?: return ", code)
            self.assertIn("inEra(era)", code)  # and not in a later era, if it is saved only then
            self.assertNotIn("ended = true", code)
        self.assertIn("{ WallClock.eraIfRight(System.currentTimeMillis()) == era }", body(tokens, "inEra"))
        self.assertOrder(body(tokens, "startPairing"), "val era = WallClock.eraIfRight(nowMs) ?: return@exclusive null", "Pairing(era, code", "pending = opened")
        self.assertOrder(body(tokens, "redeemNow"), 'if (WallClock.eraIfRight(nowMs) != p.era) return null',
                         "constantEquals(", "mint(")
        # the user is asked, with what it does.
        self.assertOrder(body(ui, "confirmTrustClock"), "AlertDialog.Builder(this)", "R.string.trust_clock_warning",
                         "setPositiveButton(", "TokenStore.beginTrustClock(", ".show()")
        # before anything else is saved, and not if a power loss could undo it.
        self.assertIn("synchronized(saving) { tryGive(ctx, offer).also { if (it == Given.SAVED) offer.saved() }",
                      body(storage, "give"))
        self.assertEqual(storage.count("offer.saved()"), 1)

    def test_expired_token_is_refused_wherever_one_counts(self):
        tokens = source("TokenStore.kt")
        self.assertIn("match(ctx, candidate)?.takeIf { it.valid(now) }", body(tokens, "find"))
        # each commit of a request asks this again.
        self.assertRegex(body(tokens, "current"), r"\?\.takeIf \{ it\.valid\(now\) \}\n")
        self.assertIn("Permit(arrival, surfaces, TokenStore.standing(ctx, record))", source("Access.kt"))
        # what finds an expired one serves only to refuse it.
        self.assertEqual(len(re.findall(r"\bmatch\(ctx, ", tokens)), 2)
        refusal = body(tokens, "refusal")
        self.assertIn("fun refusal(ctx: Context, candidate: String?, surface: Surface): String {", refusal)
        self.assertOrder(refusal, "match(ctx, candidate)?.takeIf { !it.valid(", "?: return BAD_TOKEN_ERROR",
                         "AuditLog.tokenRefused(ctx, expired, surface)", "return EXPIRED_ERROR")
        # the surfaces get only the text of it. putting it on record is not up to them.
        for path in SRC.glob("*.kt"):
            code = source(path.name)
            self.assertEqual(code.count("TokenStore.refusal("),
                             1 if path.name in ("HostService.kt", "CommandReceiver.kt") else 0, path.name)
            self.assertEqual(code.count("AuditLog.tokenRefused("), 1 if path.name == "TokenStore.kt" else 0, path.name)
        self.assertIn('if (record == null) return respond(client, "401 Unauthorized", error(refusal(req)))',
                      body(source("HostService.kt"), "route"))
        self.assertIn("?: return failure(AUTH_FAILED, TokenStore.refusal(ctx, get(Extras.TOKEN), Surface.INTENTS))",
                      source("CommandReceiver.kt"))

    def test_renewing_does_not_bring_back_a_request_that_ran_out(self):
        # by the end that the token had when the request came in, before what is in force now.
        self.assertRegex(body(source("TokenStore.kt"), "current"),
                         r"\{\n\s+val now = System\.currentTimeMillis\(\)\n\s+if \(!record\.valid\(now\)\) return null\n"
                         r"\s+return list\(ctx\)")
        # each surface finds the record once per request, and makes the permit from that one.
        host, receiver = source("HostService.kt"), source("CommandReceiver.kt")
        for code in (host, receiver):
            self.assertEqual(code.count("TokenStore.find("), 1)
            self.assertNotRegex(code, r"TokenStore\.(current|list)\(")
        self.assertIn("command(req, client, record, arrival)", body(host, "route"))
        self.assertEqual(body(host, "command").count("?.forClient(this, record)"), 2)
        self.assertIn("val client = permit.forClient(ctx, record)", receiver)
        # nor does anything on the way make another one, or go by another record.
        for name in ("Commands.kt", "Mcp.kt"):
            self.assertNotRegex(source(name), r"forClient\(|TokenStore\.find\(", name)
        self.assertEqual(source("Commands.kt").count("TokenStore.current(ctx, record)"), 3)
        # both what an approval does and the answer go through commits of that permit.
        access = source("Access.kt")
        self.assertIn("if (!valid()) throw Revoked()", access)
        self.assertIn("commit {\n                if (responseAllowed?.invoke() == false) throw Revoked()\n                delivering.add(delivery)\n            }", access)

    def test_only_the_user_renews_and_only_once_it_is_saved(self):
        renew = body(source("TokenStore.kt"), "beginRenew")
        # one that was dropped is not reported as done.
        self.assertOrder(renew, "Storage.offer(", "it.copy(expires = expires, ended = false)",
                         "return { Storage.give(ctx, offer) != Storage.Given.OVERRULED }")
        self.assertNotIn("Storage.take(", renew)
        for path in SRC.glob("*.kt"):
            if path.name != "TokenStore.kt":
                self.assertEqual(len(re.findall(r"\b(?:beginRenew|renew)\(", source(path.name))),
                                 1 if path.name == "MainActivity.kt" else 0, path.name)

    def test_expiry_and_renewal_are_on_record_without_the_token(self):
        log = source("AuditLog.kt")
        self.assertRegex(body(log, "changes"), r'if \(was != null && \(was\.expires != c\.expires \|\| was\.ended != c\.ended\)\)\n'
                                               r'\s+add\(if \(c\.expired\(System\.currentTimeMillis\(\)\)\) '
                                               r'"token_ended" else "token_renewed",')
        self.assertIn('"token_dated"', body(log, "dated"))
        refused = body(log, "tokenRefused")
        # a client can go on trying, so repeats are counted. a refusal does not wait.
        self.assertOrder(refused, "TOKEN_EXPIRED,", "writer.execute { tally(")
        # always, however many tallies there are, so nothing in the key may be up to a client.
        self.assertOrder(refused, "client: TokenStore.Record, surface: Surface) {", "val via = surface.name.lowercase()\n",
                         '"expired" else "clock"\n',
                         'tally(ctx, "${client.id} $via $TOKEN_EXPIRED $why", made, TOKEN_TALLY_MS, always = true)')
        self.assertNotIn("write(", refused)
        self.assertEqual(log.count("always = true"), 1)
        self.assertIn("TOKEN_TALLY_MS = 60 * 60_000L\n", log)
        self.assertOrder(body(log, "tally"), "if (known != null) {", "return true",
                         "if (always || tallies.size < TALLIES_MAX) {", "tallies[key] = Tally(entry)",
                         "endTally(ctx, key) }, forMs,", "return write(ctx, entry)")
        for name in ("changes", "dated", "tokenRefused"):
            self.assertNotRegex(body(log, name), r"\.token\b|onWriter|\bawait\(", name)

    def test_file_is_encrypted_and_nothing_falls_back_to_plain_text(self):
        storage, vault = source("Storage.kt"), source("Vault.kt")
        # the only way to make what is written, and the only place that writes.
        self.assertIn("return pack(", body(storage, "encode"))
        pack = body(storage, "pack")
        self.assertOrder(pack, "Vault.seal(", 'put("version", VERSION).put(KEY_SEALED, sealed)', "digest(json)")
        self.assertEqual(storage.count("PLAIN_VERSION"), 2)  # its definition, and contents
        self.assertIn("if (version == PLAIN_VERSION)", body(storage, "contents"))
        self.assertIn('STORE = "AndroidKeyStore"', vault)
        self.assertIn('CIPHER = "AES/GCM/NoPadding"', vault)
        # a key that is lost is an error when reading, and never made again there.
        opened = body(vault, "open")
        self.assertIn('checkNotNull(existing()) { "the key is gone" }', opened)
        self.assertNotRegex(opened, r"generate|catch")
        # one that does not work is replaced only if nothing that can be read depends on it.
        self.assertOrder(body(vault, "seal"), "encrypt(existing() ?: generate(), plain)", "if (!replace) throw e",
                         "encrypt(generate(), plain)")
        self.assertIn("replace = onDisk == null)", pack)
        # the keystore may be slow, so never with the access lock, or on the main thread.
        self.assertOrder(body(storage, "write"), "encode(state, open)", "Access.exclusive")
        for path in SRC.glob("*.kt"):
            if path.name not in ("Storage.kt", "Vault.kt"):
                self.assertNotIn("Vault.", source(path.name), path.name)

    def test_plain_file_is_replaced_at_once_and_on_record(self):
        storage = source("Storage.kt")
        # until then it counts as not saved, so any save replaces it.
        self.assertIn("onDisk = if (plain) null else state", body(storage, "find"))
        self.assertOrder(body(storage, "load"), "read(ctx)", "if (synchronized(saving) { plain }) encryptPlain(ctx)",
                         "AuditLog.started(")
        self.assertOrder(body(storage, "encryptPlain"), "R.string.dated_toast", "save(ctx)")
        self.assertOrder(body(storage, "read"), "AuditLog.recover(", "inForce = found ?: EMPTY", "if (found != null && plain) {",
                         "AuditLog.dated(found.clients)", "journal = unlogged() + dated", "owed.addAll(dated)",
                         "AuditLog.changed(ctx, dated)")
        self.assertOrder(body(storage, "write"), "file.land()", "plain = false")

    def test_only_the_file_that_was_saved_last_counts(self):
        storage, anchor = source("Storage.kt"), source("Anchor.kt")
        # both count from before the rename until the new one is safe, and it is reported as saved
        # only once nothing else counts. each step returns only when it is on disk.
        write = body(storage, "write")
        # and nothing counts as synced from before the anchor may have more, however expect ends.
        self.assertOrder(write, "file.prepare(it)", "val before = possible\n", "val safe = synced\n", "synced = false\n",
                         "possible = before + print\n", "anchor(ctx).expect(possible)", "file.land()",
                         "giveUp(ctx, file, print, before, safe, renaming)", "synced = sync(file) && pin(ctx, print)",
                         "if (synced) tellGone(open)")
        self.assertEqual(re.findall(r"\bpossible = (.*)", write), ["before + print"])
        self.assertEqual(re.findall(r"\bsynced = (.*)", write), ["false", "sync(file) && pin(ctx, print)"])
        self.assertOrder(body(anchor, "write"), "file.prepare(", "file.land()", "sync()")
        self.assertIn("open fun sync() = file.sync()\n", anchor)
        self.assertNotIn("catch", anchor)
        # a content that did not get its place is taken out again, unless it may be there after all: only
        # if the rename was tried. otherwise the file is not looked at, so failing to read it changes
        # nothing. that is synced only if it was before, and the anchor is as it was.
        self.assertEqual(re.findall(r"\brenaming = .*", write),
                         ["renaming = false", "renaming = true; file.land() } } }"])
        self.assertRegex(body(storage, "giveUp"),
                         r"if \(renaming\) \{\n"
                         r"\s+val there = try \{ printOf\(file\.read\(\)\) \} catch \(_: Exception\) \{ return \}\n"
                         r"\s+if \(there == print\) return\n\s+\}\n\s+possible = before\n\s+file\.discard\(\)\n"
                         r"\s+synced = try \{ anchor\(ctx\)\.expect\(before\); safe \} catch \(_: Exception\) \{ false \}\n")
        self.assertEqual(len(re.findall(r"(?<!fun )\bgiveUp\(", storage)), 1)
        # an equal state is not enough for a save to have nothing to do.
        self.assertIn("if (now == onDisk && synced) return true\n", body(storage, "flush"))
        # pin is called only once the file is safe, and says so only once the anchor is.
        self.assertOrder(body(storage, "pin"), "possible = listOf(print)\n",
                         "try { anchor(ctx).pin(print); true } catch (_: Exception) { false }")
        self.assertEqual((storage.count(".expect("), storage.count(".pin(")), (2, 1))
        # an anchor that a start finds may not be synced, whatever it says.
        self.assertOrder(body(storage, "settle"), "val only = anchored == listOf(print)\n",
                         "return only && syncAnchor(ctx) || pin(ctx, print)\n")
        self.assertIn("try { anchor(ctx).sync(); true } catch (_: Exception) { false }", body(storage, "syncAnchor"))
        self.assertEqual(len(re.findall(r"anchored == listOf\(", storage)), 1)
        # it is looked at before anything in the file is, and a failure to read it is not caught.
        find = body(storage, "find")
        self.assertOrder(find, "val anchored = anchor(ctx).read()", "file.read()",
                         'check(anchored == null || print in anchored) { "not what was saved last" }',
                         "if (content != null) {", "contents(content)", "decode(found)",
                         "synced = !plain && sync(file) && settle(ctx, anchored, print)", "return state",
                         "synced = settle(ctx, anchored, print)", "return EMPTY")
        self.assertEqual(find.count("synced = "), 2)
        # starting over does not make a file count that was refused.
        self.assertEqual(re.findall(r"possible = (.*\S)", find.split("if (content != null) {")[0]),
                         ["emptyList()", "anchored ?: emptyList()"])
        self.assertOrder(find, "decode(found)", "possible = anchored ?: listOf(print)")
        # all of the file counts, and that there is none is something else than not knowing.
        self.assertIn("if (content == null) Anchor.NONE else digest(content)", storage)
        self.assertIn("file.read() ?: return null", body(anchor, "read"))
        # in another directory than the file, and one that is there from the start.
        self.assertIn("?: Anchor(ctx.applicationContext.dataDir)", storage)
        self.assertIn("?: StateFile(ctx.applicationContext.filesDir)", storage)
        for path in SRC.glob("*.kt"):
            if path.name not in ("Storage.kt", "Anchor.kt", "StateFile.kt"):
                self.assertNotRegex(source(path.name), r"\bAnchor\b", path.name)

    def test_plain_text_is_taken_over_only_once(self):
        find = body(source("Storage.kt"), "find")
        # without an anchor only a plain file is taken, and with one only what it has: so once the
        # encrypted file is pinned no plain one is. nothing in the file itself has a say in that.
        self.assertOrder(find, "print in anchored", 'check(anchored != null || found.plain) { "the anchor is gone" }',
                         "decode(found)")
        # a first start with nothing there makes one too.
        # and leaves no tokens in plain text beside the file, which nothing would replace.
        self.assertOrder(find, "check(!oldFormat)", "file.discard()", "synced = settle(ctx, anchored, print)", "return EMPTY")
        # nothing takes an anchor, or the file, away: only what was not put in place.
        anchor, file = source("Anchor.kt"), source("StateFile.kt")
        self.assertNotRegex(anchor, r"delete|discard|unlink|Os\.remove")
        self.assertNotRegex(file, r"unlink|Os\.remove")
        self.assertEqual(re.findall(r"\S*delete\S*", file), ["next.delete()"])
        self.assertIn("next.delete()", body(file, "discard"))

    def test_secrets_are_copied_as_such_and_taken_back(self):
        clipboard, ui = source("Clipboard.kt"), source("MainActivity.kt")
        for path in SRC.glob("*.kt"):
            if path.name != "Clipboard.kt":
                self.assertNotRegex(source(path.name), r"ClipboardManager|ClipData|setPrimaryClip", path.name)
        # all but the address is a secret.
        self.assertEqual(re.findall(r"Clipboard\.copy\(.*?\)", ui), ["Clipboard.copy(this, it)"])
        self.assertIn("addressValue()?.let { Clipboard.copy(this, it) }", ui)
        self.assertEqual(ui.count("Clipboard.copySecret("), 2)
        self.assertIn('EXTRA_SENSITIVE = "android.content.extra.IS_SENSITIVE"', clipboard)
        # marked before it gets there.
        self.assertOrder(body(clipboard, "copySecret"), "putBoolean(EXTRA_SENSITIVE, true)", "put(app, clip)",
                         "main.postDelayed(it, keepMs)")
        # only what is known to be this very copy is cleared, whatever keeps android from telling.
        self.assertOrder(body(clipboard, "put"), "main.removeCallbacks(it)", "overdue = null", "setPrimaryClip(clip)")
        # the mark alone proves nothing, since anyone can copy it: the text has to be the same too.
        self.assertOrder(body(clipboard, "clear"), "overdue = null\n", "clipboard.primaryClipDescription\n",
                         "if (about != null && about.extras?.getString(EXTRA_COPY) != secret.copy) return\n",
                         "val now = if (about == null) null else clipboard.primaryClip\n",
                         "if (now == null) {\n", "overdue = secret\n", "if (!secret.isIn(now)) return\n",
                         "clearPrimaryClip()", 'setPrimaryClip(ClipData.newPlainText("", ""))')
        known = clipboard.split("fun isIn(", 1)[1].split("\n        }\n", 1)[0]
        self.assertOrder(known, "clip.itemCount != 1 || ", "getString(EXTRA_COPY) != copy) return false\n",
                         "clip.getItemAt(0).text ?: return false\n",
                         "return MessageDigest.isEqual(digest(text.toString()), known)")
        self.assertIn('MessageDigest.getInstance("SHA-256")', body(clipboard, "digest"))
        self.assertEqual(clipboard.count("clearPrimaryClip()"), 1)
        self.assertEqual(clipboard.count("setPrimaryClip("), 2)  # to copy, and to clear on an old android
        # if it could not be told, it is tried again when it can be.
        self.assertIn("overdue?.let { clear(ctx.applicationContext, it) }", body(clipboard, "inFront"))
        self.assertIn("if (hasFocus) Clipboard.inFront(this)", body(ui, "onWindowFocusChanged"))
        # what is there is read only for that, after its mark, and the secret is not kept.
        self.assertEqual(len(re.findall(r"\.primaryClip\b|getPrimaryClip\(", clipboard)), 1)
        self.assertIn("private class Secret(val copy: String, private val known: ByteArray) {", clipboard)
        self.assertIn("Secret(UUID.randomUUID().toString(), digest(value))", body(clipboard, "copySecret"))
        self.assertIn("pages[index].id == R.id.page_clients) window.addFlags(", body(ui, "showTab"))


class LimitsTest(unittest.TestCase):
    assertOrder = DurableChangesTest.assertOrder

    def setUp(self):
        self.host = source("HostService.kt")
        self.limits = {k: float(v.replace("_", "")) for k, v in
                       re.findall(r"const val (\w+) = ([\d_.]+)L?\n", source("Protocol.kt"))}

    def test_reading_is_limited_and_waiting_for_the_user_is_not(self):
        serve = self.host.split("private fun serve(", 1)[1].split("\n    }\n", 1)[0]
        self.assertOrder(serve, "parseRequest(BufferedInputStream(Timed(client)))", "catch (_: SocketTimeoutException)",
                         "408 Request Timeout", "route(request, client, arrival)")
        self.assertRegex(self.host, r"if \(left <= 0\) throw SocketTimeoutException\(.*\)\n"
                                    r"\s+client\.soTimeout = minOf\(left, Host\.READ_IDLE_MS\)\.toInt\(\)")
        # every read of a request goes through that.
        self.assertEqual(self.host.count("getInputStream()"), 2)  # Timed, and what is thrown away
        self.assertLessEqual(self.limits["READ_IDLE_MS"], self.limits["READ_TOTAL_MS"])
        self.assertLess(self.limits["READ_TOTAL_MS"], self.limits["PROMPT_TIMEOUT_HTTP_MS"])
        self.assertEqual(self.limits["PROMPT_TIMEOUT_HTTP_MS"], 120_000)
        for name in ("Commands.kt", "MimicService.kt", "Mcp.kt", "Access.kt"):
            self.assertNotRegex(source(name), r"READ_(IDLE|TOTAL)_MS|soTimeout", name)

    def test_queues_are_bounded(self):
        for name in ("HostService.kt", "CommandReceiver.kt"):
            self.assertNotIn("Executors.", source(name), name)
            self.assertIn("ArrayBlockingQueue(", source(name))
        self.assertOrder(body(self.host, "accept"), "from.crowded(client)", "429 Too Many Requests",
                         "enqueue(from, client, arrival)", "503 Service Unavailable")
        self.assertIn("RejectedExecutionException", body(source("CommandReceiver.kt"), "onReceive"))
        # one client that waits for approvals leaves workers for the others, and so does one
        # address of the vpn, whatever it does.
        self.assertLess(self.limits["MAX_CLIENT_REQUESTS"], self.limits["WORKERS"])
        self.assertLess(self.limits["MAX_PEER_CONNECTIONS"], self.limits["WORKERS"])
        self.assertIn("> Host.MAX_PEER_CONNECTIONS", body(self.host, "crowded"))

    def test_the_line_ends_on_time_and_not_when_a_worker_is_free(self):
        enqueue = body(self.host, "enqueue")
        self.assertOrder(enqueue, "watchdog.schedule(expire, Host.QUEUE_MAX_MS, TimeUnit.MILLISECONDS)", "from.serve(serve)")
        expire = enqueue.split("val expire = Runnable {", 1)[1]
        self.assertOrder(expire, "taken.compareAndSet(false, true)", "from.unqueue(serve)", "expired(from, client)")
        # either the worker or the timer gets it, never both.
        self.assertEqual(enqueue.count("taken.compareAndSet(false, true)"), 3)
        # the timer may be late, so the worker goes by the clock.
        self.assertIn("val startBy = SystemClock.elapsedRealtime() + Host.QUEUE_MAX_MS\n", enqueue)
        self.assertIn("if (SystemClock.elapsedRealtime() < startBy) work(from, client, arrival) else expired(from, client)\n",
                      enqueue)
        self.assertEqual(self.host.count("work(from, client, arrival)"), 1)
        self.assertEqual(self.host.count("QUEUE_MAX_MS"), 2)
        # the timer has other sockets to look after, so it does not write to any.
        refuse, expired = (self.host.split(f"private fun {name}(", 1)[1].split("\n    }\n", 1)[0]
                           for name in ("refuse", "expired"))
        self.assertNotIn("respond(", enqueue + refuse + expired)
        self.assertIn("from.refuse(Runnable { turnAway(", refuse)
        self.assertOrder(expired, "turnAway(from, client, \"503 Service Unavailable\", Limits.BUSY_ERROR)", "from.expire(tell)")

    def test_those_that_waited_do_not_compete_with_those_that_do_not_fit(self):
        # a pool of their own, with a thread for all that can be in line.
        self.assertIn("private val expirers = pool(Host.MAX_QUEUED, Host.MAX_QUEUED)", self.host)
        self.assertIn("allowCoreThreadTimeOut(true)", self.host)
        self.assertGreater(self.limits["EXPIRERS_IDLE_MS"], 0)  # or that throws
        self.assertEqual(len(re.findall(r"\btryRun\(expirers, ", self.host)), 1)
        self.assertEqual(self.host.count("from.expire("), 1)
        self.assertEqual(self.host.count("from.refuse("), 1)
        for pool in ("workers", "refusers", "expirers"):
            self.assertIn(f"{pool}.shutdownNow()", self.host)
        # even one after the other, they would be told before the next ones have waited as long.
        self.assertLess(self.limits["REFUSE_DRAIN_MS"], self.limits["QUEUE_MAX_MS"])

    def test_the_head_of_a_request_is_limited_as_a_whole(self):
        head = self.host.split("private class Head(", 1)[1].split("\n    }\n", 1)[0]
        self.assertOrder(head, "private var left = Host.MAX_HEAD_BYTES", "input.read()", "if (--left < 0) return null",
                         "sb.append(")
        parse = self.host.split("private fun parseRequest(", 1)[1].split("\n    }\n", 1)[0]
        self.assertEqual(parse.count("Head("), 1)  # one for all lines
        self.assertEqual(parse.count("head.line()"), 2)
        self.assertNotIn("input.read", parse)
        kib = int(re.search(r"MAX_HEAD_BYTES = (\d+) \* 1024\n", source("Protocol.kt")).group(1))
        self.assertLessEqual(kib, 64)

    def test_what_is_parsed_without_a_token_is_small_and_flat(self):
        parse = self.host.split("private fun parseRequest(", 1)[1].split("\n    }\n", 1)[0]
        # by its length, before there is room for the body.
        self.assertOrder(parse, "if (path == Host.PAIR_PATH) Host.MAX_PAIR_BYTES else Host.MAX_BODY_BYTES",
                         "if (length !in 0..most) return null", "readBody(input, length)")
        self.assertIn("req.path == Host.PAIR_PATH) return pair(", body(self.host, "route"))
        self.assertLessEqual(self.limits["MAX_PAIR_BYTES"], 8192)
        self.assertLessEqual(self.limits["MAX_PAIR_FIELDS"], 16)
        # it is read piece by piece: no tree is built, and nothing nested is gone into.
        pairing = self.host.split("fun parsePairing(", 1)[1].split("\n}\n", 1)[0]
        self.assertNotRegex(pairing, r"JSONObject|JSONArray|parseJsonObject")
        self.assertOrder(pairing, "if (++count > Host.MAX_PAIR_FIELDS) return null", "json.nextName()",
                         "type == JsonToken.BEGIN_OBJECT || type == JsonToken.BEGIN_ARRAY) return null",
                         "json.skipValue()", "json.nextString()", "!= JsonToken.END_DOCUMENT) return null")
        # a label that is too long is refused on both ways in, before the code is looked at.
        for code in (self.host, source("CommandReceiver.kt")):
            self.assertOrder(code, "if (label.length > Defaults.LABEL_MAX) return ", "Limits.LABEL_ERROR", "TokenStore.redeem(")
        # with room for the longest label, if each character is an escape of six.
        self.assertGreater(self.limits["MAX_PAIR_BYTES"], 6 * 64 + 100)
        self.assertRegex(source("Protocol.kt"), r"const val LABEL_MAX = 64\b")

    def test_every_surface_counts_requests(self):
        self.assertOrder(body(self.host, "route"), '"/healthz"', "WallClock.ensureCoverage(this)",
                         '"503 Service Unavailable"', "TokenStore.find(this, req.token())",
                         "if (record != null) Limits.allowClient(record.id)", "else Limits.allowAddress(",
                         "if (!allowed) return", "if (health)", "return pair(", '"401 Unauthorized"',
                         "if (!Limits.enter(record.id)) return", "try {",
                         "command(req, client, record, arrival)", "} finally {", "Limits.leave(record.id)")
        self.assertOrder(source("CommandReceiver.kt"), "WallClock.ensureCoverage(ctx)", "TokenStore.find(", "if (!Limits.allowClient(record.id)) return",
                         "Commands.runGuarded(")

    def test_addresses_cannot_use_up_the_place_of_a_client(self):
        limits = source("Limits.kt")
        client, address = body(limits, "allowClient"), body(limits, "allowAddress")
        self.assertIn("take(clients, id, now)", client)
        self.assertNotIn("addresses", client)
        self.assertNotIn("return false", client)
        self.assertIn("take(addresses, key, now)", address)
        self.assertNotIn("clients", address)
        self.assertIn("if (addresses.size >= MAX_ADDRESSES) return false", address)

    def test_a_response_that_is_not_taken_is_given_up(self):
        write = self.host.split("internal fun respondBytes(", 1)[1]
        self.assertOrder(write, "val send = {", "watchdog.schedule(", "Host.WRITE_TIMEOUT_MS", "getOutputStream()",
                         "late.cancel(false)", "permit.deliver(")


if __name__ == "__main__":
    unittest.main()
