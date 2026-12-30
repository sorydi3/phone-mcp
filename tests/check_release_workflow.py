#!/usr/bin/env python3
"""static checks on the release workflow, fork install docs, bind wording, listener wiring, and bump.py."""

import ast
import pathlib
import re
import subprocess
import sys
import tempfile
import textwrap
import unittest
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parents[1]
WORKFLOW = ROOT / ".github/workflows/release.yml"
RELEASE_NOTES = ROOT / ".github/release-notes.md"
README = ROOT / "README.md"
STRINGS = ROOT / "app/src/main/res/values/strings.xml"
MANIFEST = ROOT / "app/src/main/AndroidManifest.xml"
KOTLIN = ROOT / "app/src/main/kotlin/com/khimaros/mimic"
DEBUG = ROOT / "app/src/debug"
MISE_TOML =ROOT / "mise.toml"
MAKEFILE = ROOT / "Makefile"
GRADLE = ROOT / "app/build.gradle.kts"
BUMP_SCRIPT = ROOT / "scripts/bump.py"
SIGNING = ROOT / "docs/fork/SIGNING.md"

APP_ID = "com.sorydi3.phonemcp"
NAMESPACE = "com.khimaros.mimic"
SECRETS = {"PHONEMCP_KEYSTORE_BASE64", "PHONEMCP_KEYSTORE_PASSWORD", "PHONEMCP_KEY_ALIAS", "PHONEMCP_KEY_PASSWORD"}

SHA_USES = re.compile(r"^\s*-?\s*uses:\s*([^\s#]+)")
FULL_SHA = re.compile(r"^[^@]+@[0-9a-f]{40}$")
BAD_TAG_GLOB = re.compile(r"v\[0-9\]\+")
STRICT_TAG_REGEX = r"^v[0-9]+\.[0-9]+\.[0-9]+$"
LOCAL_PATH = re.compile(r"(/home/|/Users/)")


def kotlin(name):
    """a kotlin source file without its comments."""
    return re.sub(r"(?m)(^|\s)//.*$", "", (KOTLIN / name).read_text(encoding="utf-8"))


def member(text, signature):
    """a member function of a top-level object, from its signature to its closing brace.
    if it is written `= Access.exclusive {` (or revoking), all of it is under the lock."""
    assert text.count(signature) == 1, f"expected exactly one {signature}"
    return signature + text.split(signature, 1)[1].split("\n    }\n", 1)[0] + "\n    }\n"


class ReleaseWorkflowTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.text = WORKFLOW.read_text(encoding="utf-8")

    def test_exists_and_ascii(self):
        self.assertTrue(WORKFLOW.is_file())
        self.assertTrue(self.text.isascii(), "workflow must be ASCII only")

    def test_tag_glob_and_strict_regex(self):
        top = self.text.split("\njobs:", 1)[0]
        self.assertIsNone(
            BAD_TAG_GLOB.search(top),
            "github actions tag filters use glob syntax, not regex '+'",
        )
        self.assertIn("v[0-9]*.[0-9]*.[0-9]*", top)
        self.assertIn(STRICT_TAG_REGEX, self.text)

    def test_check_job_validates_manifest_version(self):
        # the check job must fail fast when app/build.gradle.kts versionName != tag.
        after_check = self.text.split("\n  check:\n", 1)[1]
        check_job = after_check.split("\n  apk:\n", 1)[0]
        self.assertIn("actions/checkout@", check_job)
        self.assertIn("GITHUB_REF_NAME#v", check_job)
        self.assertIn("app/build.gradle.kts", check_job)
        self.assertIn("mimicVersionName", check_job)

    def test_actions_pinned_to_full_sha(self):
        for path in (WORKFLOW, WORKFLOW.with_name("ci.yml")):
            with self.subTest(workflow=path.name):
                lines = path.read_text(encoding="utf-8").splitlines()
                uses = [m.group(1) for line in lines if (m := SHA_USES.match(line))]
                self.assertTrue(uses, "expected at least one uses: step")
                for ref in uses:
                    self.assertRegex(ref, FULL_SHA, f"action not pinned to 40-char sha: {ref}")

    def test_concurrency_and_least_privilege(self):
        self.assertIn("group: release-${{ github.ref }}", self.text)
        self.assertIn("cancel-in-progress: false", self.text)
        # top-level permissions must be read-only (write belongs only on publish).
        top = self.text.split("\njobs:", 1)[0]
        self.assertIn("contents: read", top)
        self.assertNotIn("contents: write", top)

    def test_no_workflow_level_secrets_or_local_paths(self):
        top_code = "\n".join(
            line for line in self.text.split("\njobs:", 1)[0].splitlines()
            if not line.lstrip().startswith("#")
        )
        self.assertNotIn("secrets.", top_code, "scope secrets to individual steps, not workflow env")
        self.assertIsNone(LOCAL_PATH.search(self.text), "no local home paths in workflow")

    def test_uses_gh_release_verify_tag_and_checksums(self):
        self.assertNotIn("softprops/action-gh-release", self.text)
        self.assertIn("gh release create", self.text)
        self.assertIn("--verify-tag", self.text)
        self.assertIn("SHA256SUMS", self.text)

    def test_release_notes_and_publish(self):
        self.assertTrue(RELEASE_NOTES.is_file(), ".github/release-notes.md missing")
        notes = RELEASE_NOTES.read_text(encoding="utf-8")
        self.assertTrue(notes.isascii(), ".github/release-notes.md must be ASCII only")
        self.assertIsNone(LOCAL_PATH.search(notes), "no local home paths in release notes")
        for token in (
            "## install",
            "## quick start",
            ".apk",
            "SHA256SUMS",
        ):
            self.assertIn(token, notes)

        publish_job = self.text.split("\n  publish:\n", 1)[1]
        self.assertIn("actions/checkout@", publish_job)
        self.assertIn('--notes "$(cat .github/release-notes.md)"', publish_job)
        self.assertIn("--generate-notes", publish_job)
        self.assertIn("phone-mcp-*.apk", publish_job)
        self.assertIn("SHA256SUMS", publish_job)

    def test_mise_and_makefile_contract(self):
        mise = MISE_TOML.read_text(encoding="utf-8")
        self.assertTrue(mise.isascii(), "mise.toml must be ASCII only")
        for tool in ("java =", "gradle =", "python =", "uv ="):
            self.assertIn(tool, mise, f"mise.toml must pin {tool}")

        mk = MAKEFILE.read_text(encoding="utf-8")
        for target in (
            "build:",
            "lint:",
            "test:",
            "test-e2e:",
            "precommit:",
            "bump:",
            "release:",
            "clean:",
            "clean-intermediates:",
        ):
            self.assertIn(target, mk, f"Makefile missing canonical target {target}")
        self.assertRegex(mk, r"(?m)^precommit:.*\blint\b.*\btest\b.*\bbuild\b.*\btest-e2e\b")
        self.assertRegex(mk, r"(?m)^test-e2e:.*\bbuild\b")
        self.assertIn("mise exec --", mk)

    def test_android_signing_verification_and_no_overwrite(self):
        # keep mimic's release-key signing, apk verification, and no-overwrite guard.
        self.assertIn("gh release view", self.text)
        self.assertIn("RUNNER_TEMP/release.jks", self.text)
        self.assertIn("if: always()", self.text)
        self.assertIn("aapt2", self.text)
        self.assertIn("dump badging", self.text)
        self.assertIn("apksigner", self.text)
        self.assertIn("CN=Android Debug", self.text)

    def test_runs_only_for_a_tag_and_not_without_the_forks_key(self):
        trigger = self.text.split("\non:\n", 1)[1].split("\npermissions:", 1)[0]
        self.assertEqual(trigger.split(), ["push:", "tags:", "-", '"v[0-9]*.[0-9]*.[0-9]*"'])
        self.assertEqual(set(re.findall(r"secrets\.(\w+)", self.text)), SECRETS)
        # it gives up before it builds.
        self.assertLess(self.text.index('if [ -z "$KEYSTORE_BASE64" ]'), self.text.index("make release"))
        # the build reads what the workflow sets.
        gradle = GRADLE.read_text(encoding="utf-8")
        for name in re.findall(r'\benv\("(\w+)"\)', gradle):
            self.assertRegex(self.text, rf"(?m)^          {name}: \$\{{\{{ ", name)
        for text in (self.text, gradle, MAKEFILE.read_text(encoding="utf-8")):
            self.assertNotRegex(text, r"MIMIC_KEY")

    def test_signing_docs_name_the_secrets_and_no_values(self):
        docs = SIGNING.read_text(encoding="utf-8")
        for name in SECRETS:
            self.assertIn(f"`{name}`", docs)
        self.assertIsNone(re.search(r"[A-Za-z0-9+/=]{80,}", docs), "this looks like a key")
        self.assertNotRegex(docs, r"-(store|key)pass\b")
        ignored = (ROOT / ".gitignore").read_text(encoding="utf-8").split()
        self.assertIn("*.jks", ignored)


class SmokeGateTest(unittest.TestCase):
    """ci checks the smoke report against a list of names, which has to be all of the marked tests."""

    @classmethod
    def setUpClass(cls):
        ci = WORKFLOW.with_name("ci.yml").read_text(encoding="utf-8")
        cls.script = textwrap.dedent(ci.split("python3 - <<'PY'\n", 1)[1].split("\n          PY\n", 1)[0])
        assign = next(n for n in ast.parse(cls.script).body
                      if isinstance(n, ast.Assign) and n.targets[0].id == "expected")
        cls.names = [ast.literal_eval(name) for name in assign.value.elts]

    def test_names_are_exactly_the_marked_tests(self):
        tree = ast.parse((ROOT / "tests/test_e2e.py").read_text(encoding="utf-8"))
        marked = [f.name for f in tree.body if isinstance(f, ast.FunctionDef)
                  and any(ast.unparse(d) == "pytest.mark.emulator_smoke" for d in f.decorator_list)]
        self.assertEqual(sorted(name.split("[", 1)[0] for name in self.names), sorted(marked))
        self.assertEqual(len(self.names), 11)

    def run_gate(self, names, skipped=None):
        cases = "".join(f'<testcase name="{n}">{"<skipped/>" if n == skipped else ""}</testcase>' for n in names)
        with tempfile.TemporaryDirectory() as tmp:
            report = pathlib.Path(tmp) / "diagnostics/smoke.xml"
            report.parent.mkdir()
            report.write_text(f"<testsuites><testsuite>{cases}</testsuite></testsuites>", encoding="utf-8")
            return subprocess.run([sys.executable, "-c", self.script], cwd=tmp, capture_output=True, text=True)

    def test_gate_takes_all_of_them_and_nothing_else(self):
        proc = self.run_gate(self.names)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        for proc in (self.run_gate(self.names[1:]), self.run_gate(self.names, skipped=self.names[0]),
                     self.run_gate(self.names + ["test_other"]), self.run_gate(self.names + self.names[:1])):
            self.assertEqual(proc.returncode, 1)
            self.assertIn("Expected all 11 smoke tests without skips", proc.stderr)


class IdentityTest(unittest.TestCase):
    """the app is APP_ID to android, and its classes are in NAMESPACE. whatever mixes the two
    up fails only on a device, or worse: the app would not recognize its own screen."""

    def test_gradle_has_the_forks_id_and_upstreams_namespace(self):
        gradle = GRADLE.read_text(encoding="utf-8")
        self.assertEqual(re.findall(r'\bapplicationId = "([^"]+)"', gradle), [APP_ID])
        self.assertEqual(re.findall(r'\bnamespace = "([^"]+)"', gradle), [NAMESPACE])
        self.assertNotIn("applicationIdSuffix", gradle)  # the cli and the tests know one id

    def test_code_does_not_spell_out_either_name(self):
        for path in (ROOT / "app/src").rglob("*.kt"):
            code = re.sub(r"(?m)^package .*$", "", path.read_text(encoding="utf-8"))
            for name in (APP_ID, NAMESPACE):
                self.assertNotIn(name, code, path)

    def test_own_app_is_recognized_by_its_application_id(self):
        service, tree = kotlin("MimicService.kt"), kotlin("NodeTree.kt")
        self.assertIn("isOwn(root: AccessibilityNodeInfo): Boolean = root.packageName?.toString() == packageName",
                      service)
        self.assertIn("if (owner == packageName) throw", service)
        self.assertEqual(service.count("if (app == packageName && "), 2)
        self.assertIn("node.packageName?.toString() == BuildConfig.APPLICATION_ID", tree)
        for name in ("creds", "audit_state", "audit_list"):
            self.assertIn(f'"${{BuildConfig.APPLICATION_ID}}:id/{name}"', tree)

    def test_intent_actions_are_under_the_application_id(self):
        self.assertIn('const val PREFIX = "${BuildConfig.APPLICATION_ID}.action."', kotlin("Protocol.kt"))
        name = "{http://schemas.android.com/apk/res/android}name"
        for path, prefix in ((MANIFEST, "${applicationId}.action."),
                             (DEBUG / "AndroidManifest.xml", "${applicationId}.test.")):
            actions = [a.get(name) for a in ET.parse(path).getroot().iter("action")]
            own = [a for a in actions if not a.startswith("android.")]
            self.assertTrue(own, path)
            for action in own:
                self.assertTrue(action.startswith(prefix), action)

    def test_settings_activity_is_a_class_name(self):
        # android puts the applicationId in front of it by itself.
        config = ET.parse(ROOT / "app/src/main/res/xml/accessibility_service_config.xml").getroot()
        self.assertEqual(config.get("{http://schemas.android.com/apk/res/android}settingsActivity"),
                         f"{NAMESPACE}.MainActivity")

    def test_components_are_written_in_full(self):
        cli = (ROOT / "cli/mimic").read_text(encoding="utf-8")
        self.assertIn(f'\nPKG="{APP_ID}"\nCOMPONENT="$PKG/{NAMESPACE}.CommandReceiver"\n'
                      'ACT_PREFIX="$PKG.action."\n', cli)
        for path in ("tests/adb.py", "scripts/render_media.py"):
            text = (ROOT / path).read_text(encoding="utf-8")
            self.assertRegex(text, rf'(?m)^PKG = "{re.escape(APP_ID)}"', path)
            self.assertRegex(text, rf'(?m)^CLASSES = "{re.escape(NAMESPACE)}"', path)
        for path in ("tests/adb.py", "tests/test_e2e.py", "scripts/render_media.py"):
            text = (ROOT / path).read_text(encoding="utf-8")
            self.assertNotRegex(text, r"PKG\}/(\.|\{PKG\})", path)
        self.assertIn(f"adb uninstall {APP_ID}\n", MAKEFILE.read_text(encoding="utf-8"))

    def test_the_user_sees_the_forks_name(self):
        strings = {s.get("name"): s.text for s in ET.parse(STRINGS).getroot().iter("string")}
        self.assertEqual(strings["app_name"], "Phone MCP")
        self.assertIn("setContentTitle(getString(R.string.app_name))", kotlin("HostService.kt"))
        # the cli and the header keep their names.
        for name, text in strings.items():
            self.assertNotIn("mimic", re.sub(r"mimic pair|x-mimic-token", "", text), name)

    def test_upstream_is_credited(self):
        fork = (ROOT / "FORK.md").read_text(encoding="utf-8")
        for part in ("Fork of khimaros/mimic (GPL-3.0)", "30013eb9b7c270525278500e098d57ccfea2c590", APP_ID, NAMESPACE):
            self.assertIn(part, fork)
        self.assertIn("khimaros/mimic", README.read_text(encoding="utf-8"))
        self.assertIn("GNU GENERAL PUBLIC LICENSE", (ROOT / "LICENSE").read_text(encoding="utf-8"))


class ForkDocsTest(unittest.TestCase):
    def test_install_docs_point_only_to_this_fork(self):
        for path in (README, RELEASE_NOTES):
            with self.subTest(path=path.name):
                text = path.read_text(encoding="utf-8").lower()
                self.assertNotIn("obtainium", text)
                self.assertNotIn("github.com/khimaros", text)
                self.assertIn("upstream mimic releases do not include this fork's hardening", text)

    def test_bind_wording_does_not_claim_tailscale(self):
        self.assertIn("not proof of tailscale", README.read_text(encoding="utf-8").lower())
        strings = {s.get("name"): s.text for s in ET.parse(STRINGS).getroot().iter("string")}
        self.assertIn("not proof of tailscale", strings["bind_warning"])


class ListenerWiringTest(unittest.TestCase):
    """source checks only: that the pieces are connected. the behavior (vpn gone,
    address reassigned, open connections, malformed input) is covered by the e2e
    tests, which need a device."""

    def test_network_monitoring_is_permitted_and_registered(self):
        name = "{http://schemas.android.com/apk/res/android}name"
        granted = {p.get(name) for p in ET.parse(MANIFEST).getroot().iter("uses-permission")}
        self.assertIn("android.permission.ACCESS_NETWORK_STATE", granted)
        host = (KOTLIN / "HostService.kt").read_text(encoding="utf-8")
        self.assertIn(".registerNetworkCallback(", host)
        self.assertIn(".unregisterNetworkCallback(", host)
        self.assertIn("removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)", host)

    def test_retiring_a_listener_takes_its_connections(self):
        host = (KOTLIN / "HostService.kt").read_text(encoding="utf-8")
        retire = host.split("fun retire()", 1)[1].split("\n        }\n", 1)[0]
        for step in ("Access.exclusive {", "generation.retire()", "server.close()", "client.close()",
                     "workers.shutdownNow()"):
            self.assertIn(step, retire)
        close = host.split("private fun closeListener()", 1)[1].split("\n    }\n", 1)[0]
        self.assertIn("listener?.retire()", close)

    def test_requests_act_only_through_a_permit(self):
        # every surface hands its permit on to the command core, with a prompt deadline
        # computed right before the call from that surface's own timeout.
        for name, start, timeout, permit in (
            ("HostService.kt", "SystemClock.uptimeMillis()", "PROMPT_TIMEOUT_HTTP_MS", "permit"),
            ("Mcp.kt", "SystemClock.uptimeMillis()", "PROMPT_TIMEOUT_HTTP_MS", "permit"),
            ("CommandReceiver.kt", "arrived", "PROMPT_TIMEOUT_INTENTS_MS", "client, endBy"),
        ):
            text = kotlin(name)
            self.assertEqual(text.count("Commands.runGuarded("), 1, name)
            self.assertRegex(
                text,
                rf"val promptBy = {re.escape(start)} \+ Defaults\.{timeout}\n"
                rf"\s+val result = Commands\.runGuarded\(.*, promptBy, {permit}\)\n", name)
        self.assertIn("val arrived = SystemClock.uptimeMillis()", text)
        self.assertIn("val client = permit.forClient(ctx, record)", text)
        # a command runs after a check (if exempt from approval), after the commit that
        # decides, or after the commit that remembers the answer. the last two share one
        # lambda, command, which also starts launches. admitted is that, if it is in time; the
        # commit that remembers the answer looks at the time itself.
        core = kotlin("Commands.kt")
        guarded = member(core, "fun runGuarded(")
        self.assertRegex(guarded, r"if \(cls == null\) \{\n\s+permit\.check\(\)\n\s+if \(action != Cmd\.STATUS\) \{\n"
                                  r"\s+entry\.log\(AuditLog\.INVALID\)\n\s+return fail\(.*\)\n\s+\}\n"
                                  r"\s+entry\.log\(AuditLog\.EXEMPT\)\n"
                                  r"\s+return inTime \{ run\(ctx, action, get\)\.also \{ "
                                  r"\(it\.data as\? JSONObject\)\?\.put\(\"token_expires\", record\.expires\)\?\.put\(\"keep_awake\", KeepAwake\.status\(record\.id\)\) \} \}\n\s+\}\n")
        # what is added to that result is the client's own expiry and wake status. Nothing else is
        # added, or goes by that time: the permit does (see TokenStore.current).
        self.assertEqual(core.count("token_expires"), 1)
        self.assertEqual(len(re.findall(r"\bexpires\b", core)), 1)
        self.assertEqual(guarded.count(".also {"), 3)  # inTime's, this one, and the target's
        self.assertIn("val result = if (launch != null) start(ctx, launch, get) "
                      "else run(ctx, action, get, target, endBy)\n", guarded)
        self.assertIn("val admitted = { inTime(command) }\n", guarded)
        # nothing else runs or starts anything: each count is the definition and the uses above
        # (and, for start, the parameter of inTime by that name).
        self.assertEqual(len(re.findall(r"\brun\(", core)), 3)
        self.assertEqual(len(re.findall(r"\bstart\(", core)), 3)
        self.assertEqual(len(re.findall(r"\bdispatch\(", core)), 2)
        self.assertIn("dispatch(service, app, action, get, endBy)", member(core, "fun run("))
        self.assertEqual(core.count("startActivity("), 1)
        self.assertIn("startActivity(", member(core, "private fun start("))
        for path in KOTLIN.glob("*.kt"):
            self.assertNotRegex(kotlin(path.name), r"\bCommands\.run\(", path.name)
        # command is used twice: in admitted, for ALLOW, and in ask, which gets it with the permit.
        self.assertEqual(len(re.findall(r"\badmitted\b", core)), 2)
        self.assertEqual(len(re.findall(r"(?<!unknown )\bcommand\b", guarded)), 3)
        # each decision is named with what follows from it, and there is no else: one that is
        # added later does not compile until someone says what it means. matched whole, so that
        # nothing else leads to a command.
        self.assertRegex(
            guarded,
            r"fun follow\(decision: Permissions\.Decision, allowed: \(\) -> Result\): Result = when \(decision\) \{\n"
            r"\s+Permissions\.Decision\.ALLOW -> allowed\(\)\n"
            r"\s+Permissions\.Decision\.DENY -> \{\n"
            r"\s+entry\.log\(AuditLog\.DENIED\)\n"
            r"\s+deniedRequest = true\n\s+denied\(ctx, cls, target\)\n"
            r"\s+\}\n"
            r"\s+Permissions\.Decision\.ASK -> \{\n"
            r"\s+ask\(ctx, record, cls, target, launch\?\.shown, promptBy, permit, entry, endBy, capOnly,\n\s+attempt, \{ deniedRequest = true \}, ::resolvePreview\) \{ approved = true; command\(\) \}\n\s+\}\n"
            r"\s+\}\n"
            # decided, logged, and decided again, and only an ALLOW of the second time runs it.
            r"\s+return follow\(initial\) \{\n"
            r"\s+if \(entry\.log\(AuditLog\.ALLOWED\)\) follow\(decide\(\), admitted\) else fail\(AuditLog\.ERROR\)\n"
            r"\s+\}\n")
        self.assertIn("enum class Decision { ALLOW, DENY, ASK }", kotlin("Permissions.kt"))
        self.assertEqual(len(re.findall(r"\bfollow\(", guarded)), 3)
        self.assertEqual(len(re.findall(r"\bdecide\b", guarded)), 3)
        self.assertEqual(guarded.count("permit.commit {"), 5)
        decide = guarded.split("val decide = {", 1)[1].split("\n            }\n", 1)[0]
        self.assertIn("permit.commit {", decide)
        for step in ("TokenStore.current(ctx, record) ?: throw Access.Revoked()",
                     "rule == Permissions.Decision.DENY", "scope?.covers(", "client.mode", "else -> Permissions.Decision.ASK"):
            self.assertIn(step, decide)
        self.assertNotIn("record.mode", core)  # as old as the token check
        ask = member(core, "private fun ask(")
        self.assertEqual(len(re.findall(r"\bcommand\b", ask)), 2)  # the parameter and its use
        # Only a successful command can publish the session. A denial never reaches it.
        checks = ["takePromptTurn(", "if (deniedNow)", "resolve(service)", "service.promptPermission(",
                  "if (!outcome.allowed)", "if (detail.unavailable)", "val result = command()"]
        positions = [ask.index(step) for step in checks]
        self.assertEqual(positions, sorted(positions))
        ask = ask[ask.index("val outcome = try"):]
        order = [ask.index(s) for s in (
            "permit.await {", "if (!outcome.allowed) {", "return denied(ctx, cls, target)",
            "val grant = if", "val inTime = permit.commit {", "!stands()", "!permit.sessionCurrent()",
            "if (!inTime) {", "val result = command()", "if (result.ok && !result.late && grant != null)",
            "Sessions.save(grant, receipt, epoch, stands)")]
        self.assertEqual(order, sorted(order))
        self.assertEqual(ask.count("Sessions.save("), 1)
        self.assertNotIn("Permissions.remember(", ask)
        self.assertIn("Sessions.guarded(stillAllowed)", guarded)
        self.assertIn("Sessions.grant()?.covers(", guarded)
        # a code is redeemed only inside a commit, and a surface changes only in set().
        tokens = (KOTLIN / "TokenStore.kt").read_text(encoding="utf-8")
        self.assertIn("permit.commit { redeemNow(ctx, code, nowMs, label) }", tokens)
        self.assertEqual(tokens.count("redeemNow("), 2)
        state = (KOTLIN / "AppState.kt").read_text(encoding="utf-8")
        self.assertIn("= Access.switch(surface) {", state)
        self.assertNotRegex(state, r"putBoolean\(KEY_(INTENTS|HTTP|MCP)\b")

    def test_token_list_changes_only_under_the_lock(self):
        # Storage has the list, and replaces it only under the lock (see check_access.py for
        # the saving). revoking also stops requests in progress.
        tokens = kotlin("TokenStore.kt")
        self.assertRegex(member(tokens, "fun startPairing("), r"\A[^{]*= Access\.exclusive \{\n")
        self.assertRegex(member(tokens, "internal fun drop("), r"\A[^{]*= Access\.revoking \{\n")
        # clear is beginClear and then, at once, the save that it returns. beginClear is matched
        # whole: all it does itself is under the lock, and the save comes after, without it.
        self.assertRegex(member(tokens, "internal fun beginClear("),
                         r"\A[^{]*\(\) -> Unit \{\n"
                         r"\s+Access\.revoking \{\n"
                         r"\s+Sessions\.kill\(\)\n\s+Storage\.take\(ctx, \{ true \}\) \{ it\.copy\(clients = emptyList\(\), rules = emptyMap\(\)\) \}\n"
                         r"\s+\}\n"
                         r"\s+return \{ Storage\.save\(ctx\) \}\n"
                         r"    \}\n\Z")
        for name in ("TokenStore.kt", "Permissions.kt"):
            self.assertNotIn(".edit()", kotlin(name), name)
        # mint is called with the lock held: by beginMintLegacy, and by redeemNow (in redeem's commit).
        self.assertEqual(len(re.findall(r"\bmint\(ctx", tokens)), 3)
        self.assertIn("mint(ctx,", member(tokens, "private fun redeemNow("))
        # success is reported only after the save; one that fails throws. a begin function
        # changes memory and returns the save, which the function without begin runs at once.
        for change, steps in (
            ("fun redeem(", ("Storage.requireWorker()", "Storage.load(ctx)",
                             "val minted = permit.commit { redeemNow(ctx, code, nowMs, label) } ?: return null\n",
                             "return saved(ctx, minted) ?: throw Access.Revoked()\n")),
            ("fun mintLegacy(", ("Storage.requireWorker()",
                                 "return beginMintLegacy(ctx, label)()\n")),
            ("internal fun beginMintLegacy(", (
                "val minted = Access.exclusive { mint(ctx, Defaults.KIND_LEGACY, label, draw) } ?: return { null }\n",
                "return { saved(ctx, minted) }\n")),
            ("private fun saved(", (
                "if (Storage.give(ctx, minted.offer) == Storage.Given.OVERRULED) return null\n",
                "return minted.record\n")),
            ("fun revoke(", ("Storage.requireWorker()", "return beginRevoke(ctx, id)()\n")),
            ("internal fun beginRevoke(", ("val found = drop(ctx, id)\n", "return { Storage.save(ctx); found }\n")),
            ("fun clear(", ("Storage.requireWorker()", "beginClear(ctx)()\n")),
            ("fun setMode(", ("Storage.requireWorker()", "return beginSetMode(ctx, id, mode)()\n")),
            ("internal fun beginSetMode(", (
                "if (mode == Defaults.MODE_ALLOW_ALL) {", "val offer = Storage.offer(",
                "return { Storage.give(ctx, offer); true }\n", "Access.exclusive { Storage.take(",
                "return { Storage.save(ctx); true }\n")),
        ):
            code = member(tokens, change)
            for step in steps:
                self.assertIn(step, code, change)
            order = [code.index(s) for s in steps]
            self.assertEqual(order, sorted(order), change)
        # drop does not save, so the app itself uses it only through TokenStore.
        for path in KOTLIN.glob("*.kt"):
            self.assertNotIn("TokenStore.drop(", kotlin(path.name), path.name)

    def test_responses_are_admitted_by_the_clients_permit(self):
        host = (KOTLIN / "HostService.kt").read_text(encoding="utf-8")
        for surface in ("MCP", "HTTP"):
            self.assertIn(f"arrival.permit(this, Surface.{surface})?.forClient(this, record)", host)
        for answer in ("respond(client, status, body, permit)",
                       "respondBytes(client, \"200 OK\", data, imageMime(get(Extras.FORMAT)), permit)",
                       "respond(client, \"200 OK\", result.toJson().toString(), permit)",
                       "respond(client, \"200 OK\", answer, permit.forClient(this, rec))"):
            self.assertIn(answer, host)
        # one place writes, after serializing, and only once admitted.
        self.assertEqual(host.count("getOutputStream()"), 1)
        write = host.split("internal fun respondBytes(", 1)[1]
        order = [write.index(s) for s in ("toByteArray(", "val send = {", "getOutputStream()", "permit.deliver(")]
        self.assertEqual(order, sorted(order))
        intents = (KOTLIN / "CommandReceiver.kt").read_text(encoding="utf-8")
        self.assertIn("reply.permit.deliver(cancel = {}) { send(pending, reply) }", intents)
        self.assertIn("permit.forClient(ctx, rec))", intents)
        self.assertIn("envelope(result), client)", intents)
        # sending, and cancelling, happen outside the lock.
        access = (KOTLIN / "Access.kt").read_text(encoding="utf-8")
        deliver = access.split("fun deliver(", 1)[1]
        self.assertIn("commit {\n                if (responseAllowed?.invoke() == false) throw Revoked()\n                delivering.add(delivery)\n            }\n            try {\n                send()\n", deliver)
        self.assertIn("\n        for (delivery in cancelled) delivery.cancel()\n", access)

    def test_test_hooks_are_debug_only_and_need_a_shell_permission(self):
        for path in (ROOT / "app/src/main").rglob("*"):
            if path.suffix in (".kt", ".xml"):
                text = path.read_text(encoding="utf-8")
                for name in ("TestHooks", "PromptProvider", "TestChoice", "TestInfo", "FaultyStorage"):
                    self.assertNotIn(name, text, path)
        self.assertTrue((DEBUG / "kotlin/com/khimaros/mimic/TestHooks.kt").is_file())
        android = "{http://schemas.android.com/apk/res/android}"
        manifest = ET.parse(DEBUG / "AndroidManifest.xml").getroot()
        provider, = manifest.iter("provider")
        self.assertEqual(provider.get(android + "name"), ".PromptProvider")
        self.assertEqual(provider.get(android + "authorities"), "${applicationId}.prompt")
        self.assertEqual(provider.get(android + "permission"), "android.permission.DUMP")
        receivers = list(manifest.iter("receiver"))
        self.assertEqual([r.get(android + "name") for r in receivers], [".TestHooks"])
        self.assertEqual(receivers[0].get(android + "permission"), "android.permission.DUMP")

    def test_request_bodies_use_guarded_parsers(self):
        host = (KOTLIN / "HostService.kt").read_text(encoding="utf-8")
        mcp = (KOTLIN / "Mcp.kt").read_text(encoding="utf-8")
        self.assertEqual(re.findall(r"JSONObject\((?:req\.)?body\)", host + mcp), ["JSONObject(body)"])
        helper = host.split("fun parseJsonObject(", 1)[1]
        self.assertIn("JSONObject(body)", helper)
        self.assertIn("catch (_: StackOverflowError)", helper)
        self.assertIn("if (path == Host.PAIR_PATH) Host.MAX_PAIR_BYTES else Host.MAX_BODY_BYTES\n"
                      "        if (length !in 0..most) return null", host)
        # what anyone may send without a token does not even get there.
        self.assertEqual(len(re.findall(r"(?<!fun )\bparseJsonObject\(", host + mcp)), 1)
        self.assertEqual(mcp.count("mcpJson(body)"), 1)
        parser = (KOTLIN / "McpJson.kt").read_text(encoding="utf-8")
        self.assertIn("require(depth <= 64)", parser)
        self.assertIn("require(reader.peek() == JsonToken.END_DOCUMENT)", parser)
        self.assertIn("val args = parsePairing(req.body)\n", host)

    def test_status_and_address_report_the_effective_bind(self):
        commands = (KOTLIN / "Commands.kt").read_text(encoding="utf-8")
        self.assertIn('.put("bind", HostService.boundAddress', commands)
        self.assertIn('.put("bind_saved", AppState.bindAddress(ctx))', commands)
        ui = (KOTLIN / "MainActivity.kt").read_text(encoding="utf-8")
        self.assertIn("fun addressValue(): String? = HostService.boundAddress", ui)
        self.assertNotIn("http://$currentBind", ui)


class BumpScriptTest(unittest.TestCase):
    def _run_bump(self, initial_version: str, *args: str) -> tuple[subprocess.CompletedProcess, str]:
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            app_dir = root / "app"
            app_dir.mkdir()
            gradle_text = GRADLE.read_text(encoding="utf-8")
            gradle_text = re.sub(
                r'(val\s+mimicVersionName\s*=\s*")[^"]+(")',
                rf"\g<1>{initial_version}\g<2>",
                gradle_text,
                count=1,
            )
            gradle_path = app_dir / "build.gradle.kts"
            gradle_path.write_text(gradle_text, encoding="utf-8")
            proc = subprocess.run(
                [sys.executable, str(BUMP_SCRIPT), "--root", str(root), *args],
                capture_output=True,
                text=True,
                check=False,
            )
            return proc, gradle_path.read_text(encoding="utf-8")

    def test_bump_script_and_makefile_wired(self):
        self.assertTrue(BUMP_SCRIPT.is_file(), "scripts/bump.py missing")
        self.assertTrue(BUMP_SCRIPT.read_text(encoding="utf-8").isascii())
        mk = MAKEFILE.read_text(encoding="utf-8")
        self.assertIn("bump:", mk)
        self.assertIn("scripts/bump.py", mk)
        gradle = GRADLE.read_text(encoding="utf-8")
        self.assertIn("(major * 10_000 + minor * 100 + patch) * 10_000", gradle)
        self.assertIn("major in 0..20", gradle)

    def test_default_minor_bump_resets_patch(self):
        proc, updated = self._run_bump("0.9.6")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn('val mimicVersionName = "0.10.0"', updated)
        self.assertIn("0.9.6 (9060000) -> 0.10.0 (10000000)", proc.stdout)
        self.assertIn('git commit -am "release v0.10.0" && git tag v0.10.0', proc.stdout)

    def test_audit_patch_version_code(self):
        proc, _ = self._run_bump("0.11.0", "--level", "patch")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("0.11.0 (10030001) -> 0.11.1 (10030002)", proc.stdout)

    def test_patch_major_and_explicit_version(self):
        proc, updated = self._run_bump("0.6.0", "--level", "patch")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn('val mimicVersionName = "0.6.1"', updated)
        self.assertIn("0.6.0 (6000000) -> 0.6.1 (6010000)", proc.stdout)

        proc, updated = self._run_bump("0.6.0", "--level", "major")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn('val mimicVersionName = "1.0.0"', updated)
        self.assertIn("0.6.0 (6000000) -> 1.0.0 (100000000)", proc.stdout)

        proc, updated = self._run_bump("0.6.0", "--version", "v2.3.4")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn('val mimicVersionName = "2.3.4"', updated)
        self.assertIn("0.6.0 (6000000) -> 2.3.4 (203040000)", proc.stdout)

    def test_rejects_invalid_version_and_build_override(self):
        proc, _ = self._run_bump("0.6.0", "--version", "0.100.0")
        self.assertNotEqual(proc.returncode, 0)

        proc, _ = self._run_bump("0.6.0", "--version", "21.0.0")
        self.assertNotEqual(proc.returncode, 0)

        proc, _ = self._run_bump("0.6.0", "--build", "7000000")
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("derived", proc.stderr)


if __name__ == "__main__":
    unittest.main()
