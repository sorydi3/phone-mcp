#!/usr/bin/env python3
"""static checks on authorization guarantees, for hosts without a device: a change to who
may do what is on disk before it is reported as done, a launch starts only the app it was
authorized for, a command on the screen acts only on the app it was authorized for, blocked
apps are out of reach, and passwords are masked. they read the source, so they show how it
is written and not that it works: the device tests are test_revocation_survives_a_crash and
those after it in test_e2e.py."""

import pathlib
import re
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
        self.assertOrder(body(storage, "write"), "file.prepare(encode(state))",
                         "val landed = Access.exclusive { wanted().also { if (it) file.land() } }\n",
                         "if (!landed) return Written.DROPPED", "return Written.FAILED", "onDisk = state",
                         "synced = sync(file)", "return Written.LANDED")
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
        decode = body(storage, "decode")
        self.assertOrder(decode, "== digest(json)", "JSONObject(", 'all.getInt("version") == VERSION', "return State(")
        self.assertNotIn("catch", decode)
        for name in ("TokenStore.kt", "Permissions.kt"):
            self.assertNotIn("catch", body(source(name), "decode"), name)
        read = body(storage, "read")
        self.assertOrder(read, "try { find(ctx) } catch (_: Exception) { null }", "inForce = found ?: EMPTY",
                         "unreadable = found == null")
        # it is reported, and not overwritten until the user changes something.
        self.assertOrder(body(storage, "note"),
                         "unreadable -> if (oldFormat) Problem.OLD_FORMAT else Problem.UNREADABLE", "-> null")
        self.assertOrder(body(storage, "flush"), "if (unreadable) return false", "write(ctx, now)")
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
            ("TokenStore.kt", ("redeem", "mintLegacy", "revoke", "clear", "setMode")),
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
                        if way != "{ false }":
                            self.assertRegex(way, r"^\{ (Storage\.(save|give)|saved)\(ctx\b.*\}$")
        self.assertIn("Storage.give(ctx, minted.offer)", body(source("TokenStore.kt"), "saved"))

    def test_access_is_given_only_after_it_is_saved(self):
        storage = source("Storage.kt")
        # the offer is written on top of all that is in force. if that changes before the
        # file is replaced, it is not; if it changes after, the offer goes on top of that.
        self.assertOrder(body(storage, "tryGive"), "while (true) {",
                         "Access.exclusive { if (offer in waiting) state(ctx) else null }",
                         "write(ctx, offer.change(base)) {", "offer in waiting && state(ctx) == base",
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
        self.assertIn("Storage.Offer(id, SUBJECT_CLIENT, again = false, text, fits) {", body(tokens, "mint"))
        self.assertOrder(body(storage, "tryGive"), "if (offer in waiting) state(ctx) else null",
                         "if (!offer.fits(base)) return if (fail(offer)) null else Given.OVERRULED\n",
                         "write(ctx, offer.change(base))")
        # and no clients are recovered while it is being saved: both have `saving`.
        self.assertIn("synchronized(saving) { tryGive(ctx, offer)", body(storage, "give"))
        self.assertIn("synchronized(saving) { ((!unreadable || read(ctx))", body(storage, "retry"))
        self.assertRegex(body(storage, "load"), r"synchronized\(saving\) \{\n.*\bread\(ctx\)")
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
        self.assertOrder(pairing, "presenting++", "TokenStore.startPairing(", "copy(code)")
        self.assertOrder(legacy, "val mine = ++presenting", "TokenStore.beginMintLegacy(",
                         "if (mine == presenting && rec != null", "creds.text = ", "copy(rec.token)")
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
        self.assertRegex(tell, r"Handler\(Looper\.getMainLooper\(\)\)\.post \{ Toast\.makeText\(app, "
                               r"R\.string\.not_synced_toast, .*\.show\(\) \}")
        # it does not depend on the ui or the accessibility service.
        self.assertNotIn("MimicService", tell)

    def test_cancelled_token_is_not_published(self):
        self.assertIn("if (Storage.give(ctx, minted.offer) == Storage.Given.OVERRULED) return null",
                      body(source("TokenStore.kt"), "saved"))
        ui = source("MainActivity.kt")
        self.assertRegex(ui, r"TokenStore\.beginMintLegacy\(.*\{ rec ->\n"
                             r"(\s*\n)*\s+if \(mine == presenting && rec != null && TokenStore\.current\(applicationContext, rec\) != null\) \{\n"
                             r"\s+creds\.text = .*rec\.token\)\n\s+copy\(rec\.token\)\n\s+\}\n\s+\}\n")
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
        self.assertIn("= Access.exclusive { waiting.remove(offer) && failed.add(offer) }", body(storage, "fail"))
        self.assertIn("Access.exclusive { offer.again && failed.remove(offer) && waiting.add(offer) }",
                      body(storage, "retry"))
        for step, count in (("failed.add(", 1), ("failed.remove(", 1), ("waiting.remove(", 2), ("waiting.add(", 2)):
            self.assertEqual(storage.count(step), count, step)
        self.assertNotIn("finally", body(storage, "give"))

    def test_remembered_answer_is_saved_and_its_failure_is_told(self):
        self.assertIn("Permissions.saveAnswer(", body(source("Commands.kt"), "ask"))
        answer = body(source("Permissions.kt"), "saveAnswer")
        self.assertOrder(answer, "Storage.give(ctx, answer.approval)", "Storage.save(ctx)",
                         "catch (_: Storage.NotSaved)", "tellNotSaved()")

    def test_ui_tells_what_failed_and_offers_to_retry(self):
        ui = source("MainActivity.kt")
        self.assertIn("R.string.not_saved_toast", body(ui, "change"))
        # the failures count by themselves, whether or not the file is out of date.
        self.assertIn("showNotSaved(Storage.problem(), Storage.failures())", body(ui, "refresh"))
        self.assertIn("if (problem == null && failures.isEmpty()) return", body(ui, "showNotSaved"))
        self.assertIn("Storage.retry(applicationContext)", body(ui, "showNotSaved"))
        self.assertIn("Storage.onChanged = storageListener", ui)

    def test_ui_takes_access_away_at_once_and_saves_off_the_main_thread(self):
        ui = source("MainActivity.kt")
        change = "mintLegacy|revoke|clear|setMode"
        self.assertNotRegex(ui, rf"\b(TokenStore|Permissions)\.({change})\(")
        calls = re.findall(r"(.*)\b(?:TokenStore|Permissions)\.begin[A-Z]\w*\(", ui)
        self.assertEqual(len(calls), 5)
        for before in calls:
            self.assertTrue(before.endswith("change({ "), before)
        self.assertOrder(body(ui, "change"), "val save = begin()", "SAVER.execute {", "save()")
        self.assertRegex(body(ui, "refresh"), r"\{\n\s+if \(changing > 0 && clients\.childCount > 0\) return")
        # the first step may not wait for the disk.
        tokens, rules = source("TokenStore.kt"), source("Permissions.kt")
        for text, name in ((tokens, "beginRevoke"), (tokens, "beginClear"), (tokens, "beginMintLegacy"),
                           (tokens, "beginSetMode"), (rules, "beginRevoke")):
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
        self.assertIn("(launch?.target ?: targetOf(cls)).also { requireUnblocked(ctx, cls, it) }", guarded)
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

    def test_only_a_launcher_entry_starts_without_the_user_seeing_the_intent(self):
        resolve = body(self.text, "resolveLaunch")
        # the two that do not go through asked(): what the app offers to launchers.
        self.assertOrder(resolve, "if (component in launcherEntries(ctx, component.packageName))",
                         "Launch(component.packageName, launcherEntry(component))", "else asked(")
        self.assertIn("launcherEntries(ctx, pkg).firstOrNull()?.let { Launch(pkg, launcherEntry(it)) }", resolve)
        self.assertEqual(len(re.findall(r"\bLaunch\(", resolve + body(self.text, "resolveImplicit"))), 4)
        self.assertIn("Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg)",
                      body(self.text, "launcherEntries"))
        # android's own prefers CATEGORY_INFO.
        for path in SRC.glob("*.kt"):
            self.assertNotIn("getLaunchIntentForPackage", source(path.name), path.name)
        # a blocked app is refused before anything about the intent can be.
        self.assertOrder(body(self.text, "asked"), "if (Blocklist.blocks(ctx, target)) throw Blocklist.Refused(Blocklist.ERROR)",
                         "Launch(target, intent, shown = describe(intent))")
        # whatever the mode, the grants, or the approval switch say.
        self.assertOrder(body(self.text, "runGuarded"), "AppState.requireApproval(ctx)", "Permissions.decision(",
                         "launch.shown != null",
                         "if (mustAsk && decided == Permissions.Decision.ALLOW) Permissions.Decision.ASK else decided")
        # all of it is shown, and the answer is not remembered.
        describe = body(self.text, "describe")
        for part in ("intent.action", "intent.dataString", "intent.`package`", "intent.component", "plain(it)",
                     "require(text.length <= Defaults.INTENT_SHOWN_MAX)"):
            self.assertIn(part, describe)
        self.assertNotRegex(describe, r"take\(|substring|ellipsi")
        self.assertIn("promptPermission(record.label, record.id, cls, target, shown, promptBy)", body(self.text, "ask"))
        prompt = body(source("MimicService.kt"), "showPrompt")
        self.assertIn("getString(R.string.prompt_intent_fmt, intent)", prompt)
        self.assertRegex(prompt, r"intent != null \|\| .* -> Permissions\.Scope\.ONCE\n")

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
                         "AppState.requireApproval(ctx)", "Permissions.decision(")
        # the very name that prompts and errors have in them, and then the screen.
        self.assertOrder(body(commands, "requireUnblocked"),
                         "if (Blocklist.blocks(ctx, target)) throw Blocklist.Refused(Blocklist.ERROR)",
                         "requireAllowed(target)")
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
            ("globalNav", "requireAllowed(app)", "performGlobalAction("),
            ("clickNode", "requireClick(app, n)", "n.performAction("),
            ("setNodeText", "requireTouchable(app)", "node.performAction("),
            ("activeRoot", "requireAllowed(app)", "rootInActiveWindow"),
            ("captureScreenshot", "requireCapturable(app)", "shoot("),
            # and what these go by.
            ("requireGesture", "requireTouchable(app)", "Blocklist.PASSWORD_ERROR"),
            ("requireClick", "requireTouchable(app)", "Blocklist.PASSWORD_ERROR"),
            ("requireTouchable", "allowedRoots(app)", "Blocklist.OWN_ERROR"),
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
        for part in ("shown.map", "rootInActiveWindow", "Blocklist.blocks(", "Blocklist.UNKNOWN_ERROR",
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
        self.assertRegex(body(service, "withScreen"), r"screen\.tryLock\(.*\)\) throw .*\n\s+try \{\n\s+return block\(\)\n"
                                                      r"\s+\} finally \{\n\s+screen\.unlock\(\)\n")
        self.assertEqual(service.count("screen.unlock()"), 2)  # there, and in promptPermission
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
                         "showPrompt(",
                         "mainHandler.post { removePrompt(); promptsUp.decrementAndGet() }")
        self.assertEqual(len(re.findall(r"promptsUp\.\w+AndGet\(", service)), 2)
        self.assertIn("removeViewImmediate(", body(service, "removePrompt"))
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
        self.assertIn("minOf(Defaults.GESTURE_WAIT_MS, endBy - endOf(lastsMs, endBy))", body(service, "withScreen"))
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
        self.assertOrder(body(service, "front"), "val root = rootInActiveWindow",
                         "if (promptUp()) throw Blocklist.Refused(Blocklist.OWN_ERROR)", "!isPrompt(root)) return name")
        self.assertOrder(body(service, "activeRoot"), "val root = rootInActiveWindow",
                         "if (app == packageName && (promptUp() || isPrompt(root))) throw", "return root")
        self.assertIn("if (app == packageName && (promptUp() || !activity)) throw", body(service, "allowedRoots"))
        self.assertIn("root.window?.type != AccessibilityWindowInfo.TYPE_APPLICATION", body(service, "isPrompt"))

    def test_next_prompt_waits_for_the_approved_command(self):
        ask = body(source("Commands.kt"), "ask")
        self.assertOrder(ask, "if (!permit.await { service.takePromptTurn(promptBy) }) return fail(Blocklist.BUSY_ERROR)\n"
                         "        try {", "service.promptPermission(",
                         "service.awaitPromptGone()", "permit.commit {", "admitted()", "} finally {",
                         "service.endPromptTurn()", "Permissions.saveAnswer(")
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
            if name not in ("promptPermission", "awaitPromptGone", "foregroundPackage", "takePromptTurn", "endPromptTurn"):
                self.assertEqual(first, "app", name)
        self.assertEqual(commands.count("foregroundPackage()"), body(commands, "waitForeground").count("foregroundPackage()"))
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


class PasswordTest(unittest.TestCase):
    assertOrder = DurableChangesTest.assertOrder

    def test_every_output_and_query_is_masked(self):
        tree = source("NodeTree.kt")
        # one place each reads the text, the description, and the children of a node.
        for name, read in (("textOf", "node.text?"), ("descOf", "node.contentDescription?"),
                           ("children", "node.getChild(")):
            self.assertEqual(tree.count(read), 1, read)
            self.assertOrder(body(tree, name), "if (secret(node))", "else", read)
        self.assertEqual(len(re.findall(r"(?<!android)\.text\b|\.contentDescription\b|\.getChild\b", tree)), 3)
        self.assertNotRegex(tree, r"hintText|stateDescription|tooltipText|\.extras")
        for name in ("Commands.kt", "MimicService.kt"):
            self.assertNotRegex(source(name), r"\bnode\.(text|contentDescription)\b", name)
        secret = body(tree, "secret")
        self.assertIn("node.isPassword ||", secret)
        self.assertIn("in PASSWORD_TYPES", secret)
        for kind in ("TEXT_VARIATION_PASSWORD", "TEXT_VARIATION_WEB_PASSWORD", "TEXT_VARIATION_VISIBLE_PASSWORD",
                     "NUMBER_VARIATION_PASSWORD"):
            self.assertIn(f"InputType.TYPE_{kind}", tree)

    def test_own_credentials_are_masked(self):
        tree = source("NodeTree.kt")
        self.assertIn("node.viewIdResourceName == CREDENTIAL_ID", body(tree, "secret"))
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
        self.assertIn("node.isVisibleToUser || node.isFocused", body(source("NodeTree.kt"), "showsSecret"))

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


if __name__ == "__main__":
    unittest.main()
