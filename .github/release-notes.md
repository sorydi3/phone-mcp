## install

this is a release of a hardened fork of khimaros/mimic. install only the `.apk` attached to this release (or a build from this repository's source).

**warning:** upstream mimic releases do not include this fork's hardening. do not install them or point an app updater at the upstream repository. if upstream mimic is installed, uninstall it first: android will not replace it with a build signed by a different key.

download the `.apk` and `SHA256SUMS` below, verify the checksum, and install:

```sh
sha256sum -c SHA256SUMS --ignore-missing
adb install -r mimic-*.apk
```

## quick start

1. open **mimic** on Android, enable the accessibility service in system settings, and turn on the surfaces you want (`intents`, `local http`, `mcp`).
2. tap **start pairing** in the app, then copy the CLI from a checkout of the repo and pair (from a host over ADB, run `adb forward tcp:8473 tcp:8473` first). approve the dump on the device when prompted:

```sh
cp cli/mimic ./mimic && chmod +x mimic
./mimic pair <code>
./mimic status
./mimic dump --filter interactive,visible --format compact
```
