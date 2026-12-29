# contributing

## layout

```
app/                kotlin android app (the accessibility service + receiver)
  src/main/kotlin/com/khimaros/mimic/
  src/main/res/
  src/main/AndroidManifest.xml
  src/debug/          e2e test hooks, in debug builds only (adb shell can call them)
cli/mimic            posix shell cli for termux / adb
scripts/bump.py     file-only version bumper (used by `make bump`)
tests/              python end-to-end tests (driven over adb)
SKILL.md            intent + cli reference for agents
Makefile            build / install / test entry points
mise.toml           pinned toolchain
```

the installed app is `com.sorydi3.phonemcp` (applicationId); its classes are in upstream's
`com.khimaros.mimic` (namespace), see [FORK.md](FORK.md). in code, compare with `packageName`
or `BuildConfig.APPLICATION_ID`, never with a literal. write components in full, as
`com.sorydi3.phonemcp/com.khimaros.mimic.MainActivity`.

## toolchain

`mise` pins the jdk, gradle, python, and uv toolchains. install them with:

```
mise install
```

the android sdk platform and build-tools are large and license-gated, so they
are not vendored. `mise` defaults `ANDROID_HOME` to `~/android-sdk`; install the
needed packages there (and accept licenses) once:

```
sdkmanager --sdk_root="$ANDROID_HOME" "platform-tools" "platforms;android-34" "build-tools;35.0.0"
sdkmanager --licenses
```

if your sdk lives elsewhere, export a different `ANDROID_HOME`, or set `sdk.dir`
in a `local.properties` (gitignored, takes precedence). no machine-specific paths
are checked into the repo.

## build and test

```
make            # assemble debug apk
make install    # adb install onto a connected device/emulator
make test-e2e   # python e2e over adb (skips when no device attached)
make precommit  # run before committing: lint + build + e2e
make release    # assemble release apk (see signing below)
make bump       # bump mimicVersionName (file-only, defaults to LEVEL=minor)
```

## release

`make release` runs `assembleRelease`; output is under
`app/build/outputs/apk/release/`. signing is env-gated, and the keystore is never
checked into the repo:

- with no env set, you get `app-release-unsigned.apk` (sign it yourself with
  `zipalign` + `apksigner`).
- set the signing env (`PHONEMCP_KEYSTORE`, `PHONEMCP_KEYSTORE_PASS`,
  `PHONEMCP_KEY_ALIAS`, `PHONEMCP_KEY_PASS`) to get a signed `app-release.apk`
  directly. [docs/fork/SIGNING.md](docs/fork/SIGNING.md) has the commands, and how
  to make the key.

  updates to an installed copy must use the same key (android rejects a re-sign
  with a different key unless you uninstall first).

### tagged releases

pushing a `vX.Y.Z` tag runs `.github/workflows/release.yml`, which builds the
signed release apk and attaches it with `SHA256SUMS` to a github release named
after the tag. it refuses to publish rather than ship something unusable:

- the tag must equal the `versionName` the **built apk** carries (read back with
  `aapt2 dump badging`) -- the version comes from the tagged source, never from
  the workflow. checking the artifact rather than grepping the build file means
  the check cannot quietly stop matching when that file is refactored.
- the tag must not already have a release; the workflow will not overwrite one.
- `PHONEMCP_KEYSTORE_BASE64` must be set, and the built apk must not carry a debug
  key, or every install would be un-upgradable.

the secrets (`PHONEMCP_KEYSTORE_BASE64`, `PHONEMCP_KEYSTORE_PASSWORD`,
`PHONEMCP_KEY_ALIAS`, `PHONEMCP_KEY_PASSWORD`) are set on this fork's own repository,
with the fork's own key. the workflow is active and publishes on tags that pass
the checks above. **offline key backup is still pending.**

**the keystore is the release identity and cannot be regenerated.** if it is lost, no
future build can upgrade an installed copy. [docs/fork/SIGNING.md](docs/fork/SIGNING.md)
says how to make it, back it up offline, and set the secrets.

to release, run `make bump` (defaults to `LEVEL=minor`, or pass `LEVEL=patch|major`
or `VERSION=X.Y.Z`) or edit one line at the top of `app/build.gradle.kts`, then
review `git diff`, run `make precommit`, and commit/tag/push:

```kotlin
val mimicVersionName = "0.7.0"    // -> versionCode 7000000, tag v0.7.0
```

`versionCode` is parsed from that string as
`(MAJOR * 10_000 + MINOR * 100 + PATCH) * 10_000`, so a bump is one edit and
the name and code cannot disagree. no `v` in the string -- it is the user-visible
`versionName` and reaches `BuildConfig.VERSION_NAME` and the `status` payload;
only the git tag carries the prefix. a malformed version fails the build with the
reason (`version part "v0" is not a number, in "v0.7.0"`) rather than quietly
producing a wrong code.

android refuses an update whose `versionCode` did not increase, and fixed field
widths keep that true across every bump -- `0.7.0` (7000000) < `0.9.0` (9000000)
< `0.10.0` (10000000) < `1.0.0` (100000000). a naive `major.minor.patch`
concatenation breaks exactly there. major can reach 20 (`20.99.99` -> 2099990000)
before overflowing a signed int.

the low 10,000 slots are reserved and always `0000` today (matching flutter's
`--split-per-abi` convention). mimic is pure kotlin with no native code, so it
builds one universal apk and needs no abi splits; if that ever changes, the
per-abi offset goes there so each architecture gets a distinct, ordered code from
the same release. note kotlin has no octal literals and rejects a leading zero,
so write `7000000`, never `07000000`.

## tests

`make check-access` runs the password tree fixture with Java and Kotlin
2.1.21 from mise. Missing tools skip that fixture locally and fail CI.
The debug `redacted` hook isolates platform flags on a non-editable node
and checks detached editable refusal across dumps, queries, visibility
and typing. For the Usuario and Contraseña controls it reads fabricated
Android nodes and supplies synthetic parent and sibling links to the
classifier. These controls do not exercise live WebView traversal, Android
label resolution or typing into a connected field. Verify those separately
on a device with dummy values.

prefer end-to-end integration tests over unit tests. e2e tests live in `tests/`,
are written in python, and are managed with `uv`. they install the apk, enable
the service, pair, and exercise the intent protocol against a real device or
emulator over `adb`. when no device is attached they skip rather than fail.

the suite drives whatever `adb` resolves, and it reaches the http surface through
`adb forward` to device-localhost -- so it needs the app on its default loopback
bind (a reinstall resets it; a full uninstall is the clean slate). on a machine
with more than one device, point it at one rather than letting it pick:

```
ANDROID_ADB_SERVER_PORT=<port> ANDROID_SERIAL=<serial> make test-e2e
```

the tests for the listener leaving a vpn address add network interfaces, so they need
root and skip without it. run them on a userdebug emulator (a `google_apis` image,
not a play store one).

the suite installs and configures from scratch each run, so it needs no prepared
device state -- but it does revoke existing clients, so do not aim it at a device
another client is paired to.

## workflow

- add a task to [ROADMAP.md](ROADMAP.md) before starting it; mark it done after.
- update [DESIGN.md](DESIGN.md) after architectural changes and
  [README.md](README.md) / [SKILL.md](SKILL.md) after user-visible changes.
- never regress a requirement in [REQUIREMENTS.md](REQUIREMENTS.md).
- magical constants live as named values at the top of the file that uses them,
  or in the shared protocol file (`Protocol.kt`: `Cmd`/`Actions`/`Extras`/`Defaults`).
- keep dependencies minimal. ascii only. lowercase docs and output.
- version control is the maintainer's job; do not commit, tag, or push.
