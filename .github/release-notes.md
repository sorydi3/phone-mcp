## 0.12.0

Home shows who has access and lets you pause or stop a session. Activity updates live with receipts and expandable details. Settings brings together safety, assistants, blocked apps and connections.

Approvals explain what leaves the phone and which actions may be irreversible. The session controls now distinguish accessibility overlays from the app beneath them, so a visible pill should no longer cause false own-screen refusals. Phone MCP's own screens stay off limits to assistants, and a request is refused when the app in front cannot be identified.

## install

Phone MCP (`com.sorydi3.phonemcp`) is a hardened fork of khimaros/mimic (GPL-3.0). install only the `.apk` attached to this release (or a build from this repository's source).

**warning:** upstream mimic releases do not include this fork's hardening. do not install them or point an app updater at the upstream repository. if upstream mimic (`com.khimaros.mimic`) is installed, uninstall it first: it is a separate app to android, so installing this one neither replaces it nor turns it off, and both use port 8473.

download the `.apk` and `SHA256SUMS` below, verify the checksum, and install:

```sh
sha256sum -c SHA256SUMS --ignore-missing
adb install -r phone-mcp-*.apk
```

## quick start

1. open **Phone MCP** on Android, enable the accessibility service in system settings, and turn on the surfaces you want (`intents`, `local http`, `mcp`).
2. tap **start pairing** in the app, then copy the CLI (still called `mimic`) from a checkout of the repo and pair (from a host over ADB, run `adb forward tcp:8473 tcp:8473` first). approve the dump on the device when prompted:

```sh
cp cli/mimic ./mimic && chmod +x mimic
./mimic pair <code>
./mimic status
./mimic dump --filter interactive,visible --format compact
```
