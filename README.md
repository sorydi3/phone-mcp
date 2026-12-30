# <img src="docs/media/icon.svg" alt="" width="40"> Phone MCP

an Android accessibility service that exposes screen reading and UI interaction to local automation over intents, HTTP, and MCP. a hardened fork of [khimaros/mimic](FORK.md), under the same license, GPL-3.0; the CLI, the MCP tools, and the code are still called `mimic`, and so is the app in most of the docs.

![mimic 3-up dark OLED Android screens](docs/media/hero.png)

status: active | tags: android, ai, cli

driving an Android device from a script or agent usually means slow screenshots, brittle coordinates, or root access. Phone MCP reads the live accessibility tree on-device, filters it down to named actionable elements, and drives taps, typing, scrolling, and app launches over three independently toggleable, token-gated surfaces.

## features

- **on-device tree filtering and naming**: dump the active window as JSON or compact tab-separated rows, combine `interactive`, `visible`, and `text` filters or regex queries on-device, and inherit labels from child `TextView`s so clickable rows stay named.
- **stateless UI interaction**: tap, long-press, swipe, click by text or resource-id, set text, scroll until a node appears, wait for elements, list and launch apps, or capture a fallback screenshot.
- **three independent surfaces**: reach the same command core over Android broadcast intents (`am` / `termux-am` / `adb`), a local HTTP REST API (`/v1/<cmd>`), or a built-in streamable HTTP MCP server (`/mcp`).
- **on-device approvals** let you allow one request, delegate limited navigation for ten minutes, or deny access. Pair with a one-time six-digit code and revoke tokens from the app.
- **self-contained POSIX CLI and agent skill**: copy the zero-dependency `mimic` shell CLI ([cli/mimic](cli/mimic)) and [SKILL.md](SKILL.md) from this repo.

## Session controls in 0.12.1

Check the assistant ID, app, proposed change and what leaves the phone before approving. **Allow once** covers only this request. **Allow 10 minutes** appears on eligible reads, vertical scrolling and Back (which may discard unsaved changes). It covers only that client and app for ten minutes from approval. **Don't allow** refuses the request. Older allow rules, `allow_all` and the old approval switch cannot skip this check. Existing denials and password and blocked-app protections still apply.

Typing, screenshots, launches, package listings, taps, clicks, long presses, swipes and other global actions need fresh approval. A point or selector can activate an unexpected control. Requests mentioning send, delete, pay, share, purchase, transfer, power or lock also require a decision. A prompt describes the requested change and flags unknown effects. Secret detection is heuristic. Avoid sending credentials. The preview masks likely secrets and refuses values longer than 2,000 characters.

Tap the small **MCP ●** or **Paused** button near the top corner for **Pause** or **Resume**, **Stop** and **Turn off**. The panel closes automatically after 20 seconds. It shows the state, remaining time, app, last action (tap, scroll and so on) and assistant. **More** opens **Back**. The overlay wraps and scrolls at large font sizes. It leaves bottom navigation clear and limits its height above the keyboard. Assistant gestures cannot cross it, scrolls stay below it, and it changes size only between gestures. It does not count as the app in front.

- **Pause** freezes requests. Screen-off, lock and a foreground change during a grant also pause access. Return to the app and tap **Resume**, or resume from **Activity** to ask again when the app differs. The timer keeps running. An Android action already dispatched can finish.
- **Stop** ends the session and removes allow rules for the displayed client, keeps denials and resets its mode to ask. The token can still request approval.
- **Turn off** switches off all surfaces for every assistant. Re-enable deliberately in **Settings**.
- **Back** pauses and sends Android Back to the displayed app. **Activity** can reopen the previously foreground app after a launch when known. Neither reverses edits, transmissions or copies.

**Activity** updates while open and shows current and last receipts for this service run. Receipts count admitted requests, count a scroll with a query as a screen text request too, since it returns what it finds, and track failures and denials separately. A different client starts a receipt only after approval. The private snapshot contains a client ID, package and deadlines. Approval also needs a live matching grant. Restart, revocation, clock failure or expiry prevents reuse. The audit log remains the durable history.

Thanks to Muse for the critique that shaped the approval preview, separate controls and receipts.

## quick start

this is a hardened fork of khimaros/mimic (see [FORK.md](FORK.md)). install only builds made from this repository, on Android 8.0+ (API 26+). build and install one from a checkout (toolchain setup is in [CONTRIBUTING.md](CONTRIBUTING.md)):

```sh
make
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

> **warning:** upstream mimic releases do not include this fork's hardening. do not install them or point an app updater at the upstream repository. this fork is **Phone MCP**, `com.sorydi3.phonemcp`; upstream is **mimic**, `com.khimaros.mimic`. if upstream mimic is installed, uninstall it first: it is a separate app to Android, so installing this one neither replaces it nor turns it off, and both use port 8473.

open **Phone MCP**, enable the accessibility service in system settings, turn on **local http** (plus **mcp** or **intents** as needed) under **Settings > Connection**, and tap **start pairing** under **Settings > Assistants**. then copy the CLI from a checkout of this repo and run your first screen dump (from a host over ADB, run `adb forward tcp:8473 tcp:8473` first). the dump waits for you to approve it on the device:

```sh
cp cli/mimic ./mimic && chmod +x mimic
./mimic pair <code>
./mimic status
./mimic --pretty dump --filter interactive,visible --format compact
```

for MCP clients, pair a separate read-only client per integration. see the [MCP wire contract, live checks and read-only Codex example](docs/fork/MCP-CONFORMANCE.md).

## usage

```sh
mimic dump --filter interactive,visible --format compact  # on-screen element table
mimic find login --by text                                # match nodes by text, id, or class
mimic click --id com.app:id/submit                        # click a resolved node
mimic text "hello" --id com.app:id/search                 # set text (omit target for focused field)
mimic scroll down "battery"                               # scroll until a node is visible
mimic wait Login --by text                                # block until a node appears
mimic packages settings --fuzzy                           # fuzzy-search launchable apps
mimic launch com.android.settings --wait                  # launch and wait for foreground
mimic tap 540 1200                                        # coordinate tap (also swipe, back, home)
mimic screenshot                                          # fallback PNG capture
```

every command prints a JSON envelope (`{"ok":...,"data":...}`) and exits nonzero on error. prefix `--pretty` (requires `jq`) to unwrap and format output for a terminal. see [SKILL.md](SKILL.md) for the full CLI and MCP reference.

For smaller MCP results and debug trace instructions, see [Measuring view commands](docs/view-performance.md).

## keeping the screen on

**General → Keep screen on during interaction** is on by default. With accessibility
connected, Phone MCP asks Android to keep an already lit screen on during an
interactive approval prompt, an authorized action and up to 90 seconds after success.
This covers tap, click, long press, swipe, scroll, set text, global navigation and
launch on all three surfaces. Wait only observes the screen. Like status, dump,
find, packages and screenshot, it never starts or extends this time.

The small keep-awake indicator at the top edge lets touches pass through. During
approval, the phone's approval card takes its place. Screenshots may include
the badge. Use the **General** master switch to stop access, or disable only
keep-awake to let Android use its usual timeout. Turning off the screen ends
the current lease. Phone MCP never wakes or unlocks the phone.

After 15 minutes of continuous keep-awake use, the next eligible interactive
command waits for phone approval before it runs. This can block unattended
clients for up to 120 seconds over
HTTP or MCP (8 seconds for intents).
At 15% battery or lower without charging, only an action already running can
finish with the screen held on. Authenticated status includes your own
`keep_awake.active` and `remaining_ms`. These report the app's window request.
Android can still hide overlays or turn off the screen.

## architecture

```text
CLI / curl / MCP / am  ->  token + permission gate  ->  MimicService (AccessibilityService)  ->  JSON / compact tree
                             (loopback 127.0.0.1:8473     (on-device filter, query, interact,
                              or exported broadcast)       scroll, launch, screenshot)
```

three gates protect the device: Android's system accessibility toggle, per-client secret tokens, encrypted at rest with an Android Keystore key, that expire after 30 days unless you **renew** them under **Settings > Assistants** (always required, sent only in the `x-mimic-token` header), and on-device approval. token minting (one-time pairing code or legacy reveal) and revocation are GUI-only, every surface has its own toggle alongside a global kill switch, and the HTTP/MCP server binds `127.0.0.1` by default. the only other address it accepts is one in `100.64.0.0/10` (the range Tailscale uses) on a VPN tunnel interface (`tunN` or `tailscaleN`); LAN, cellular, and all-interface binds are refused. if the VPN goes away, or another interface has the same address, the server falls back to `127.0.0.1` until that clears; the app and `status` show the address in use. **this is not proof of Tailscale**: mobile carriers and other VPNs use that range too, and Android does not tell mimic which VPN owns a tunnel. the interface check rules out carrier addresses, not other VPNs, so confirm the address in your Tailscale app before choosing it. traffic is plain HTTP, encrypted only by the VPN itself. Session approvals are required on all three surfaces.

on top of that, no client can reach the apps under **Settings > Blocked apps**, whatever it is allowed otherwise. authenticators, password managers, and major Spanish and EU banking apps are there by default; **check that yours are, and add those that are not**. detected password fields are masked and block typing into them and screenshots. [WebView label checks](DESIGN.md#password-fields) can also mask a nearby username field, blocking typing into it and screenshots. unlabelled fields, codes displayed in separate static text cells and custom PIN pads can still expose secrets, so block apps that use them. none of the default package IDs have been verified against the Play Store ([DESIGN.md](DESIGN.md) says how sure each one is).

Every launch asks for approval, including launcher entries, other activities, actions and links. a tap on an icon or a notification is opened by Android, not by mimic: mimic refuses it if it carries the name of a blocked app, but cannot always tell. a blocked app opened that way still cannot be read or controlled.

the **Activity** tab (under **Technical details**) shows what each client asked for and what was decided, and every change to clients, grants, blocked apps, surfaces, the server address, and the approval switch, without tokens, typed text, or screen content (a client does choose its own label, and what app it asks for). the same refusal over and over is counted, not listed each time. entries are chained by hashes, so changed or missing ones show; [DESIGN.md](DESIGN.md) says what that does not prove. you can export or clear the log, clients can do neither. the log is limited in size, so a busy client can push old entries out: export it if you need them. **if the log cannot be written, every command but `status` is refused**. requests are limited in size, time, number, and rate, so that a slow or eager client leaves room for others; a hostile app on the device, or several VPN peers together, can still slow the server down.

caveats: Android rate-limits accessibility screenshots to roughly one per second, background-activity-launch restrictions can block `launch` on locked screens, and `am` broadcast results from non-shell UIDs require the HTTP surface or ADB. see [DESIGN.md](DESIGN.md) for the full HTTP, MCP, and intent protocol specification.

## development

toolchains are pinned in [mise.toml](mise.toml) (the Android SDK is provided via `ANDROID_HOME` or `local.properties`):

```sh
mise install
make                      # assemble debug APK
make lint                 # Android lint checks
make test                 # workflow, brand, and media checks
make test-e2e             # Python e2e suite over ADB (skips without device)
make precommit            # full pre-commit gate
make media                # regenerate docs/media/hero.png
make release              # assemble release APK (env-gated signing)
make clean-intermediates  # remove intermediates, keep final APKs
```

see [REQUIREMENTS.md](REQUIREMENTS.md), [DESIGN.md](DESIGN.md), [ROADMAP.md](ROADMAP.md), [CONTRIBUTING.md](CONTRIBUTING.md), [SKILL.md](SKILL.md), and [LICENSE](LICENSE).
