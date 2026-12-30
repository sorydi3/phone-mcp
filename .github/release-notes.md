## 0.12.1

On a moto g77, the session controls strip covered an upper-screen tap target at (419, 197). Phone MCP refused the tap because it landed on its own controls. The strip is now a compact button in the top-right corner. Tap it to show **Pause** or **Resume**, **Stop** and **Turn off**.

Gestures can now pass outside the bounds of system windows without an accessibility root, split-screen dividers and accessibility overlays belonging to other identified apps. Phone MCP refuses gestures that intersect those windows or when their bounds are unavailable.

If Phone MCP times out waiting for an approval prompt to close, it refuses the interaction or typing request with "could not confirm the approval screen closed; try again".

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
