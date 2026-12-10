# Launcher and virtual screens contract

**Status:** design, pre-implementation.
**Parent:** `doc/ANDROID_SERVICE_ARCHITECTURE.md` (the authority).
**Related:** `doc/CLI.md` (how an API becomes a command), `doc/CONTAINER_RUNTIME.md`
(the toggle/state-machine shape this reuses), `doc/REGISTRATION_CONTRACT.md` (the
lease the local data plane verifies), and the server's
`VYZORIX/DOCUMENTATION/CONTAINER_ANDROID_APIS.md`.

One line: *a console surface that lists what is installed and launches it, plus
per-app virtual screens when the device has a shell or root — and nothing that
pretends to work when it does not.*

---

## 1. The one idea

Two capabilities that look like one, and must not be conflated:

1. **Listing and launching an installed app is ordinary Android.** With
   `QUERY_ALL_PACKAGES` an app can enumerate every package and start an exported
   activity. There is no privilege here. The trap is that this agent is
   **headless**, so a direct `startActivity` from its service is a *background
   activity start*, which Android 10+ silently drops — the same failure
   `AndroidApkInstaller` documents for the package installer.
2. **Putting a foreign app on a display you own is privileged.** AOSP's
   `isCallerAllowedToLaunchOnDisplay` gives `INTERNAL_SYSTEM_WINDOW` callers any
   display. A virtual display is *untrusted*, so the target must declare
   `FLAG_ALLOW_EMBEDDED` and the caller must hold `ACTIVITY_EMBEDDING`; a private
   display accepts only the creating uid's own activities. A third-party app holds
   none of those. Shell and root hold the first.

Therefore the contract is split:

- **Launcher** — tier 1, unprivileged. List, resolve, and launch. When the app is
  not in the foreground, the launch is a notification the user taps, never a
  silent start.
- **Screens** — tier 2/3 only. A privileged helper creates the display, launches
  the app into it, encodes it, and injects input.

The console shows **Open in virtual screen** only when the device can honour it.
There is no "it might work" path: either the tier and the mechanism are present, or
the option is absent.

---

## 2. Platform facts

These are measured from AOSP source, not inferred. They are the reason the
contract has the shape it does.

### 2.1 The launch-on-display check

`ActivityTaskSupervisor.isCallerAllowedToLaunchOnDisplay` is the gate:

```java
if (checkPermission(INTERNAL_SYSTEM_WINDOW, callingPid, callingUid) == GRANTED) {
    return true;                                   // any display
}

if (!display.isTrusted()) {                        // virtual displays are untrusted
    if ((aInfo.flags & FLAG_ALLOW_EMBEDDED) == 0) return false;
    if (checkPermission(ACTIVITY_EMBEDDING, ...) == DENIED && !uidPresentOnDisplay) {
        return false;
    }
}

if (!displayContent.isPrivate()) {                 // public trusted display
    return mUmInternal.isUserVisible(userId, displayId);
}

if (display.getOwnerUid() == callingUid) return true;   // private, owner
if (uidPresentOnDisplay) return true;                   // private, already there
return false;
```

### 2.2 Protection levels

| Permission | Protection | A third-party app |
|:--|:--|:--|
| `INTERNAL_SYSTEM_WINDOW` | `signature\|module\|recents` | cannot hold |
| `INJECT_EVENTS` | `signature` | cannot hold |
| `ACTIVITY_EMBEDDING` | `signature\|privileged` | cannot hold |
| `CAPTURE_VIDEO_OUTPUT` | `signature\|privileged` | cannot hold |

`DevicePolicyManager` / device owner grants none of these. `MediaProjection` is a
capture primitive (default display or one app, with consent); it cannot *host* an
app on a surface.

### 2.3 What the shell holds

Verified from `com.android.shell`'s manifest:

```
INTERNAL_SYSTEM_WINDOW      CAPTURE_VIDEO_OUTPUT     INJECT_EVENTS
WRITE_SECURE_SETTINGS       MANAGE_ACTIVITY_TASKS    ACCESS_SURFACE_FLINGER
READ_FRAME_BUFFER           REORDER_TASKS            FORCE_STOP_PACKAGES
QUERY_ALL_PACKAGES          START_ACTIVITIES_FROM_BACKGROUND
CHANGE_COMPONENT_ENABLED_STATE
```

What it does **not** hold: `START_ANY_ACTIVITY`. `canAccessUnexportedComponents`
returns true only for `ROOT_UID` (0) and `SYSTEM_UID` (1000), so **shell cannot
start a non-exported activity**; root can. This is the one launch difference
between tier 2 and tier 3.

### 2.4 The headless trap (tier 1)

A foreground service is not an exemption from background activity starts. From
`AndroidApkInstaller`:

> The obvious implementation — `startActivity(ACTION_VIEW)` on the APK — does not
> work from a background service. Android 10+ blocks background activity starts,
> and this app is headless.

So tier 1 "launch" is:

1. resolve the launch intent;
2. post a notification whose content intent is that launch intent (user-initiated,
   always allowed);
3. return `pending_user` with the notification id.

The console renders that as *"Sent to the device — tap the notification to open."*
It is not a failure; it is the only route the OS offers a headless app.

---

## 3. Tiers

The server's `permission.Tier` is the authority (`scoped.go`):

| Tier | Name | What it is |
|:--|:--|:--|
| 1 | `TierUnrooted` | Stock device, app uid only |
| 2 | `TierShell` | Wireless-debugging `adb shell`, uid 2000 |
| 3 | `TierRooted` | `su`, uid 0 |

### 3.1 The launch matrix

| Action | Tier 1 (app) | Tier 2 (shell) | Tier 3 (root) |
|:--|:--|:--|:--|
| List packages / APK paths | yes | yes | yes |
| Launch exported activity on primary display | notification (user taps) | `am start` directly | `am start` directly |
| Launch non-exported activity | no | **no** (`START_ANY_ACTIVITY` absent) | yes |
| Launch on a virtual display | no | yes (helper) | yes (helper) |
| Create a public virtual display | no | yes (helper holds `CAPTURE_VIDEO_OUTPUT`) | yes |
| Inject input into that display | no | yes (`INJECT_EVENTS`) | yes |
| Capture that display | no | yes (`READ_FRAME_BUFFER`) | yes |

### 3.2 What is deliberately not offered

- **Tier 1 virtual screens.** A private virtual display accepts only the app's own
  activities. Offering "open Chrome on a screen" at tier 1 would be a lie.
- **Tier 2 non-exported activities.** Shell lacks `START_ANY_ACTIVITY`. The
  activity list marks them `rootOnly`; the action is disabled with that reason.
- **Cloud screen streaming.** The screen data plane is local-mode only in v1
  (§7). Remote input injection over the relay is a much larger security surface
  and a latency problem; it is out of scope.

---

## 4. The console surface

### 4.1 `launcher` (device tab)

A device-detail tab, gated by the `launcher` surface.

| Region | Content |
|:--|:--|
| Header | Search (package, label), filter (user / system / enabled), count |
| Row | Icon, label, package, version, `system` badge, APK path (truncated) |
| Row actions | **Open**, **Open activity…**, **Open on screen 1/2**, **App info**, **Copy package**, **Copy APK path** |
| Empty | "No packages match" |
| Loading | skeleton rows, not a spinner that hides the count |
| Error | the device's own sentence, with Retry |

`Open activity…` is the Activity-Launcher parity: a dialog listing every activity
of the package with badges `LAUNCHER`, `EXPORTED`, `DISABLED`, `ROOT ONLY`,
`NO PERMISSION`. Selecting one calls `app_launch` (or `app_launch_display`) with
that component.

**APKs**: the row carries `sourceDir` and `splitSourceDirs`; the APK path is shown
and copyable. The full component/dump view remains `packages_dump`, linked from
the row; the launcher never calls the heavy dump itself.

Icons are requested over the local WS (§7.7), not through the bridge. In remote
mode the row shows a monogram; the list still works.

### 4.2 `screens` (top-level route)

A route, like `/app/terminal`, because the canvases need the full height. The
launcher's **Open on screen N** navigates here with the package and target screen.

- Two panes by default (hard cap 4, §6.4).
- Each pane: a `<canvas>` decoding H.264 (WebCodecs) or JPEG; a header with
  package/activity/display id/tier; a close button.
- Touch/pen input maps canvas coordinates to display pixels and sends
  `screens_input`.
- A pane whose app is `FLAG_SECURE` shows a "Secure window — blank by platform"
  overlay rather than a black rectangle with no explanation.
- Local mode is required. If the console is `remote`, the route shows a single
  sentence and a **Open terminal** link, not a broken canvas.

### 4.3 When the virtual-screen option appears

The option is rendered **iff all** of:

1. `canSurface('launcher', 'write')` — the server's answer, not a role guess;
2. `useLocalMode(imei, true) === 'local'` — the sealed loopback channel is up;
3. `device.tier >= 2` — from the device's session identity / `escalation_recon`;
4. the mechanism is ready: tier 2 needs `adb_shell.ready === true`; tier 3 needs
   the root probe to have succeeded.

If 1 holds but 2–4 do not, the option is shown **disabled** with the reason
("Needs Wireless debugging", "Needs root", "Open this device from local mode").
If 1 does not hold, it is not shown at all. The device still re-checks on
`app_launch_display`/`screen_create` and refuses with the same reason; the UI is
an explanation, not the enforcement point.

---

## 5. Bridge APIs

New APIs, all registered in `ApiCatalogue` and mirrored in the server's
`DeviceAPICatalog`. Tags use the existing vocabulary; no new tag is introduced
(so `ApiTagsTest` and the server's inert-tag test stay green).

### 5.1 Summary

| API | Tags | MinTier | Server action |
|:--|:--|:--|:--|
| `launcher_apps` | `data:app`, `op:read`, `protection:normal`, `visibility:private` | 1 | `devices.launcher.read` |
| `app_activities` | `data:app`, `op:read`, `protection:normal`, `visibility:private` | 1 | `devices.launcher.read` |
| `app_launch` | `data:app`, `op:write`, `protection:normal`, `visibility:private` | 1 | `devices.launcher.write` |
| `app_launch_display` | `data:app`, `op:write`, `protection:signature`, `visibility:private` | 2 | `devices.launcher.write` |
| `screen_list` | `data:private`, `op:read`, `protection:signature`, `visibility:private` | 2 | `devices.launcher.read` |
| `screen_create` | `data:private`, `op:write`, `protection:signature`, `visibility:private` | 2 | `devices.launcher.write` |
| `screen_destroy` | `data:private`, `op:write`, `protection:signature`, `visibility:private` | 2 | `devices.launcher.write` |
| `screen_input` | `data:private`, `op:write`, `protection:signature`, `visibility:private` | 2 | `devices.launcher.write` |

One capability, `devices.launcher`, covers listing, launching, and the virtual
screens. The screen path is local-mode only and is not separately grantable: a
user who may launch an app may also open it on a screen, and a user who may not
launch may not create a screen. `MinTier` still separates the tiers (1 vs 2), and
the device re-checks the mechanism.

### 5.2 `launcher_apps` (read)

Lists installed packages with exactly the fields the surface needs. Bounded and
paged; it must not repeat `packages_dump`'s OOM failure on a 1.8 GB device.

Args: `limit` (default 200, 0 = no cap), `offset`, `query` (substring on label or
package), `filter` (`user|system|all`, default `all`).

```json
{
  "packages": [
    {
      "packageName": "com.android.chrome",
      "label": "Chrome",
      "versionName": "120.0.6099.144",
      "versionCode": 609914400,
      "uid": 10123,
      "system": false,
      "enabled": true,
      "sourceDir": "/data/app/~~.../base.apk",
      "splitSourceDirs": ["/data/app/~~.../split_config.arm64_v8a.apk"],
      "launchable": true,
      "launcherActivity": "com.google.android.apps.chrome.Main",
      "activityCount": 42,
      "iconAvailable": true
    }
  ],
  "count": 1,
  "totalAvailable": 287,
  "truncated": false,
  "ownPackage": "dev.vinns.vyzorix"
}
```

`launchable` = a resolved `MAIN`/`LAUNCHER` activity exists **and** the device can
start it at its tier (exported for tiers 1–2, any for tier 3). `iconAvailable`
says the console may request the icon over the local WS (§7.7); in remote mode it
is ignored and the row shows a monogram.

Errors: `invalid_args` for a bad `filter`.

### 5.3 Icons (local WS only, v1)

There is no `app_icon` bridge API. An icon is a binary frame on the local sealed
WS (§7.7): the console sends `icons_request` for the rows in view and the device
answers with `Icon` frames. This keeps icons off the JSON path and out of the
bridge's request/response size budget. Icons are unavailable in remote mode (the
WS is loopback-only); the row falls back to a monogram. `launcher_apps.iconAvailable`
says whether a request will produce bytes.

### 5.4 `app_activities` (read)

Args: `package` (required).

```json
{
  "package": "com.android.chrome",
  "activities": [
    {
      "name": "com.google.android.apps.chrome.Main",
      "label": "Chrome",
      "exported": true,
      "enabled": true,
      "launcher": true,
      "main": true,
      "launchMode": "singleTask",
      "taskAffinity": "com.android.chrome",
      "permission": "",
      "processName": "com.android.chrome",
      "resizeable": true,
      "allowEmbedded": false,
      "rootOnly": false,
      "launchable": true
    }
  ],
  "count": 1
}
```

- `launcher` = has `MAIN` + `LAUNCHER` in an intent filter.
- `rootOnly` = `!exported` (tier 2 cannot start it; tier 3 can).
- `launchable` = `enabled && exported` at tiers 1–2; `enabled` at tier 3.
- `allowEmbedded` = `ActivityInfo.FLAG_ALLOW_EMBEDDED`. It is reported because it
  is the only way a third-party app could ever be embedded; the launcher shows it
  as a fact, not an option.

Errors: `invalid_args` (missing/unknown package).

### 5.5 `app_launch` (write)

Launches on the **primary display**, at the device's current tier.

Args:

| Arg | Required | Meaning |
|:--|:--|:--|
| `package` | yes | target package |
| `activity` | no | component; default = resolved launcher activity |
| `forceStop` | no | `true` runs `am force-stop` first (tier 2/3 only) |
| `extras` | no | JSON object of string extras (tier 2/3 only) |

Tier 1 behaviour: resolve, post a notification with the launch intent as its
content intent, return `pending_user`. It reuses the
`DeviceNotification`/`PendingIntent` pattern `AndroidApkInstaller` already proves
for the package installer. If the app happens to be in the foreground (an activity
is resumed), start directly and return `started`.

Tier 2/3 behaviour: run

```
am start-activity -S? --user current -n <pkg>/<activity>
```

and return `started` with the `am` output tail on failure.

```json
{
  "result": "started",            // started | pending_user | already_running
  "package": "com.android.chrome",
  "activity": "com.google.android.apps.chrome.Main",
  "tier": 2,
  "displayId": 0,
  "notificationId": null,
  "detail": ""
}
```

Errors: `no_launcher_activity`, `not_exported` (tier 2), `component_disabled`,
`permission_denied` (the activity's `android:permission`), `launch_failed` with the
`am` sentence.

### 5.6 `app_launch_display` (write, tier 2/3)

Launches a package/activity **into an existing virtual screen**. The screen must
have been created by `screen_create` (or the WS `screens_open`).

Args: `screenId` (required), `package` (required), `activity` (optional),
`forceStop` (optional).

Runs, through the helper (never the app process):

```
am start-activity -S? --display <displayId> --windowingMode 1 -n <pkg>/<activity>
```

Returns the same shape as `app_launch` plus `screenId` and `displayId`.

Refusals:

| Code | When |
|:--|:--|
| `tier_required` | device tier < 2 |
| `screens_unavailable` | no mechanism ready (`adb_shell.ready` false, root probe failed) |
| `no_such_screen` | unknown or destroyed `screenId` |
| `not_exported` | tier 2 and the activity is not exported |
| `screen_limit` | the per-device cap is reached |

### 5.7 `screen_list` (read, tier 2/3)

```json
{
  "screens": [
    {
      "screenId": "s1",
      "displayId": 17,
      "width": 720,
      "height": 1280,
      "dpi": 320,
      "tier": 2,
      "mechanism": "app_process",   // overlay | app_process | root
      "package": "com.android.chrome",
      "activity": "com.google.android.apps.chrome.Main",
      "state": "live",              // creating | live | closing | dead
      "createdAt": 1765270800000,
      "codec": "h264"
    }
  ],
  "count": 1,
  "max": 2
}
```

### 5.8 `screen_create` (write, tier 2/3)

Creates a display and (optionally) launches a package into it. The console uses
the WS path for interactive screens; this API exists for automation and for the
CLI (`vyzorix screen_create ...`).

Args:

| Arg | Required | Meaning |
|:--|:--|:--|
| `screenId` | no | client-chosen id; generated when absent |
| `package` | no | launch immediately |
| `activity` | no | component; default = launcher activity |
| `width` / `height` / `dpi` | no | clamped by the device and the encoder |
| `codec` | no | `h264` (default) or `jpeg` |

```json
{
  "screenId": "s1",
  "displayId": 17,
  "width": 720,
  "height": 1280,
  "dpi": 320,
  "tier": 2,
  "mechanism": "app_process",
  "codec": "h264",
  "stream": { "transport": "local-ws", "surface": "screens", "screenId": "s1" }
}
```

Errors: `tier_required`, `screens_unavailable`, `screen_limit`,
`display_unavailable` (with the OEM sentence), `launch_failed`.

### 5.9 `screen_destroy` (write, tier 2/3)

Args: `screenId`. Idempotent. Destroys the display, stops the encoder, and removes
the overlay setting if this device used mechanism A. Returns
`{"screenId": "...", "destroyed": true}`. Unknown id returns `destroyed: false`,
not an error.

### 5.10 `screen_input` (write, tier 2/3)

For automation and the CLI. The interactive console uses the WS input frame
(§7.4) instead, because a request/response round trip per finger move is too slow.

Args: `screenId`, `action` (`tap|swipe|key|text`), and the action's fields:
`x`,`y` (normalized 0..1) for `tap`; `x1`,`y1`,`x2`,`y2`,`durationMs` for `swipe`;
`keycode` for `key`; `text` for `text`.

Returns `{"screenId": "...", "injected": true}`.

---

## 6. Virtual display mechanisms

The mechanism is chosen by tier and by what is ready. The device reports it in
`screen_list` / `screen_create` as `mechanism`.

### 6.1 Tier 2, mechanism A — simulated displays

The smallest possible spike, and **not** the production path:

```
settings put global overlay_display_devices "720x1280/320;720x1280/320"
dumpsys display | grep -E 'Display [0-9]+'
am start-activity -S --display <id> --windowingMode 1 -n <pkg>/<activity>
screencap -d <id>            # or screenrecord --display-id <id> (Android 11+)
input -d <id> tap <x> <y>
```

Why it is a spike only:

- `overlay_display_devices` is a **developer option**; it is global (it changes
  the device for everyone), capped at 4, and OEM-dependent (Samsung is commonly
  black).
- Display ids shift whenever the setting changes.
- **It cannot be captured.** Verified on an API 33 emulator: the overlay displays
  appear in `cmd display get-displays` (ids 2 and 3) and `am start --display 2`
  launches an app, but `screenrecord --display-id 2` fails with *"Invalid physical
  display ID"* and `screencap -d 2` writes a 0-byte file. `screenrecord` and
  `screencap` accept only the *physical* ids from
  `dumpsys SurfaceFlinger --display-id`, and an overlay display has none. So
  mechanism A proves display creation and launch, and nothing about the stream.

It is valuable because it proves the console, the tier gate, and the launch
commands before the helper exists. It is **not** a capture path.

### 6.2 Tier 2, mechanism B — the shell helper (production)

This is scrcpy's topology, and the reason scrcpy works unrooted.

**What it is.** A small dex, built into the APK at
`assets/screens/vyzorix-screens.jar`, pushed by the app to
`/data/local/tmp/vyzorix-screens.jar`, and run as the shell uid:

```
adb shell CLASSPATH=/data/local/tmp/vyzorix-screens.jar \
  app_process /system/bin com.vyzorix.screens.Server \
  --token-stdin --width 720 --height 1280 --dpi 320
```

The token arrives on **stdin**, not argv: `/proc/<pid>/cmdline` is readable more
widely than the helper's socket, and a token in argv is a token leaked.

`app_process` runs as uid 2000 and is not subject to the hidden-API enforcement
that applies to app processes, which is what lets it call `SurfaceControl` /
`DisplayManager` internals the way scrcpy does.

**What it does, per screen:**

1. Creates a **public** virtual display (`VIRTUAL_DISPLAY_FLAG_PUBLIC` requires
   `CAPTURE_VIDEO_OUTPUT`; shell holds it) with `OWN_CONTENT_ONLY` so it does not
   mirror the primary display. Touch is enabled where the platform exposes the
   flag; a public display is otherwise a normal display.
2. Launches the target with `am start-activity --display <id> --windowingMode 1`
   (shell holds `INTERNAL_SYSTEM_WINDOW`, so the display id is honoured).
3. Encodes the display's surface with `MediaCodec` (H.264, `COLOR_FormatSurface`,
   `createInputSurface()`), emitting SPS/PPS once and Annex-B frames after.
4. Injects input with `InputManager.injectInputEvent` (shell holds `INJECT_EVENTS`).
5. Destroys the display on close, and on process death the platform removes the
   windows with it.

**How the app reaches it.** The helper binds `127.0.0.1:<port>` (proot shares the
network namespace, so loopback is shared) and the app connects directly. The link
is loopback-only and sealed with AES-256-GCM; the 32-byte key is generated by the
app and written to the helper's stdin. Another app on the device can reach the
port, but it has neither the key nor any plaintext.

**Why the helper owns the display.** The app can only create a *private* display,
and shell cannot put a foreign window on the app's private display. The display
must be created by the shell helper, which is the only party allowed to make it
public and to launch foreign activities onto it. The app orchestrates; the helper
owns.

**Verified live (2026-12-08, API 33 emulator).** The helper (a single
`screens-helper/src/.../Main.java`, dexed by `scripts/build-screens-helper.sh`)
was pushed to `/data/local/tmp` and started with `app_process`; driven over
loopback it returned `created` with `displayId: 3`, `launched` with `exit: 0` for
`com.android.settings/.Settings`, and streamed three H.264 frames. Two platform
details had to be discovered live and are load-bearing:

- `ActivityThread.systemMain()` requires `Looper.prepare()` on the calling thread,
  so the socket server runs on a worker and the main thread runs `Looper.loop()`.
- `DisplayManagerService` checks that the context's package owns the calling uid.
  The system context is `android` (uid 1000) while the helper is shell (uid 2000),
  so the display is created with a `com.android.shell` package context, through
  `DisplayManagerGlobal` + the public `VirtualDisplayConfig.Builder`.

Two transport details also had to be discovered live: each `PtyContainerExec` is
a **fresh proot**, so every container `adb` command runs `adb connect <serial>` in
the **same shell** as the push or the helper start (a new adb server otherwise has
no device); and the key travels as an **app-private file path**, not stdin, because
stdin does not survive the proot -> adb -> device-shell chain.

### 6.3 Tier 3, mechanism C — root helper

The same helper, run as uid 0 (`su -c ... app_process ...`). Differences:

- **No adb / Wireless Debugging needed** — root is the bootstrap.
- **Non-exported activities** can be launched (`canAccessUnexportedComponents`
  is true for `ROOT_UID`).
- `su` is the transport; there is no `adb forward`. The helper binds loopback and
  the app connects directly.
- SELinux is left enforcing; the helper does not `setenforce 0`. If a device's
  policy blocks a step, the error is reported, not worked around.

### 6.4 Lifecycle, flags, limits

| Concern | Rule |
|:--|:--|
| Max screens | 2 default, hard cap 4 (matches `overlay_display_devices`) |
| Resolution | requested, clamped to the encoder's supported size; default 720×1280 @ 320 dpi |
| Codec | `h264` is the v1 codec; `jpeg` (`screencap -d` loop) is only the mechanism-A spike fallback |
| Frame rate | 30 fps target, 15 fps floor; the encoder drops frames under load |
| Idle | a screen with no client for 120 s is destroyed (configurable) |
| Process death | the platform removes a virtual display's windows; `screen_list` reports `dead` |
| Cleanup | `screen_destroy`; on service stop, all screens are destroyed; mechanism A clears `overlay_display_devices` |
| Orientation | the display is created at the requested orientation; rotation is a `screens_resize`, not a recreation |

### 6.5 Capture and input details

- **H.264**: `MediaCodec` surface input; `MediaFormat` carries `csd-0`/`csd-1`
  (SPS/PPS) as `video_config`, then frames as `video_frame`. The console decodes
  with WebCodecs `VideoDecoder` (Annex-B or AVCC as negotiated).
- **JPEG fallback**: `screencap -d <id>` in a loop; each PNG/JPEG is a
  `jpeg_frame`. The console uses `createImageBitmap`. This is the spike path.
- **Input**: normalized coordinates in the WS frame; the helper maps them to
  display pixels and calls `injectInputEvent` with the correct `displayId`. For
  mechanism A, `input -d` is the fallback and is explicitly marked "laggy" in the
  UI.
- **Secure windows**: `FLAG_SECURE` content is blanked on a non-secure display.
  The contract cannot detect it reliably; the UI warns once per screen and offers
  no "fix" (a secure display needs `CAPTURE_SECURE_VIDEO_OUTPUT`, system-only).

---

## 7. Transport — the local sealed data plane

Screens are **local-mode only** in v1. The console talks to
`ws://127.0.0.1:<port>` exactly as the terminal does, using the same handshake
(`local-crypto.ts` / `LocalChannel`) and the same lease verification
(`LocalGrants.verify`). No screen bytes cross the cloud relay.

### 7.1 Reuse, not a second plane

`LocalDataServer` already multiplexes a sealed socket by the first byte:
`0x01` = PTY frame, otherwise JSON control. Screens add:

```
0x02 = screen frame
```

and a `surface` claim on the lease. The `hello` gains an optional
`"surface": "screens"`; a lease minted for screens carries
`apiAllowlist` containing only `screen_*` and `app_launch_display`, so a screens
socket cannot open a shell and a terminal socket cannot create a display.

### 7.2 The lease

The server mints it at `POST /v1/dashboard/device/:imei/screens/local-grant`
(§8), signed as today. It adds:

| Claim | Value |
|:--|:--|
| `surface` | `"screens"` |
| `tier` | the device's tier at mint time |
| `apiAllowlist` | the screen APIs the caller may use |
| `maxScreens` | the cap the device enforces |

The device verifies the signature against the pinned server key, the expiry, and
that `surface == "screens"`. A terminal lease presented to the screens surface is
refused, and vice versa.

### 7.3 Control messages (JSON, sealed)

Client → device:

```json
{ "type": "screens_open", "screenId": "s1", "package": "com.android.chrome",
  "activity": null, "width": 720, "height": 1280, "dpi": 320, "codec": "h264" }
{ "type": "screens_resize", "screenId": "s1", "width": 1080, "height": 1920, "dpi": 420 }
{ "type": "screens_close", "screenId": "s1", "reason": "user" }
{ "type": "screens_ack", "screenId": "s1", "bytes": 131072 }
{ "type": "icons_request", "packages": ["com.android.chrome"], "size": 96 }
```

Device → client:

```json
{ "type": "screens_opened", "screenId": "s1", "displayId": 17, "width": 720,
  "height": 1280, "dpi": 320, "tier": 2, "mechanism": "app_process",
  "codec": "h264", "maxScreens": 2 }
{ "type": "screens_resized", "screenId": "s1", "width": 1080, "height": 1920, "dpi": 420 }
{ "type": "screens_closed", "screenId": "s1", "reason": "user" }
{ "type": "screens_error", "screenId": "s1", "code": "tier_required",
  "detail": "virtual screens need tier 2 or higher" }
```

### 7.4 Screen frames (binary, sealed)

Mirror `PtyFrame`:

```
[1B channel = 0x02][1B type][2B length][payload]
```

| Type | Value | Payload |
|:--|:--|:--|
| `VideoConfig` | `0x01` | codec string + `csd-0`/`csd-1` (H.264), or a JPEG header |
| `VideoFrame` | `0x02` | one Annex-B access unit (H.264) |
| `JpegFrame` | `0x03` | one JPEG image |
| `Input` | `0x04` | packed input event (§7.5) |
| `Ack` | `0x05` | credits, big-endian `uint32` |
| `Error` | `0x06` | UTF-8 JSON `{code, detail}` |
| `Icon` | `0x07` | `[2B pkgLen][pkg][PNG]` (§7.7) |

Flow control is the PTY model: a bounded credit window per screen; the client
acks consumed bytes; the device pauses the encoder when the window is empty
rather than growing a queue. A frame larger than `MAX_SCREEN_PAYLOAD` (1 MiB) is
split at the codec layer, not by the transport.

### 7.5 Input payload

```
[1B action][2B x][2B y][2B x2][2B y2][2B durationMs]
```

`x`/`y` are `uint16` normalized to 0..65535 of the display's width/height, so the
device maps them without knowing the canvas size. Actions: `1=tap`, `2=down`,
`3=move`, `4=up`, `5=swipe`, `6=key`, `7=text`. `key`/`text` use the trailing
bytes as a UTF-8 string / a `uint16` keycode.

### 7.6 Reattach

`screenId` is client-chosen and stable. A reconnect with the same `screenId`
reattaches to the live display and re-sends `VideoConfig` (the client needs the
SPS/PPS again). A screen outlives a dropped socket for the idle TTL (120 s), then
is destroyed — the same rule the PTY relay uses.

### 7.7 Icons

Client → device:

```json
{ "type": "icons_request", "packages": ["com.android.chrome", "..."], "size": 96 }
```

Device → client, one `Icon` frame per package:

```
[1B channel = 0x02][1B type = 0x07][2B length][2B pkgLen][pkg][PNG bytes]
```

`size` is clamped 24–192. A package the device cannot load is answered with a
zero-length PNG, not an error, so one bad icon does not fail the batch. The
console caches by `(package, size)` and requests only rows in view. Icons are
local-mode only; a remote list uses a monogram and never sends `icons_request`.

---

## 8. Server contract

### 8.1 Resources and actions

Add to `resources.go`:

```go
ResourceDevicesLauncher Resource = "devices.launcher"

ActionDevicesLauncherRead  Action = "devices.launcher.read"
ActionDevicesLauncherWrite Action = "devices.launcher.write"
```

with a `resourceSpecs` row `{Resource: ResourceDevicesLauncher, Scope: "devices",
Levels: []Level{LevelRead, LevelWrite}}`, a `resourceScope` entry, and
`resourceByAction` entries. There is **no delete level**: destroying a screen is a
write, and there is no resource to delete. `launcher.write` stays a normal
`AccessWrite`; the tier gate, not a permission override, is what keeps the screen
path off unrooted devices.

### 8.2 Role defaults

| Role | Launcher |
|:--|:--|
| viewer | — |
| operator | read |
| admin | read + write |
| super_admin | read + write |

This follows the existing pattern: operator reads, admin writes. Viewer stays out,
as it already does for hosted apps, shell, USB and settings. There is no delete
level, so super_admin has nothing extra here.

### 8.3 Device surface catalog

```go
{Key: "launcher", Read: ActionDevicesLauncherRead, Write: ActionDevicesLauncherWrite},
```

`device_surfaces_test.go` adds `launcher` to its required list. The `screens` route
is part of the same surface: it checks `launcher.write`, local mode, and the tier;
it is not a separate tab and has no separate permission.

### 8.4 DeviceAPICatalog rows

| API | Action | MinTier |
|:--|:--|:--|
| `launcher_apps` | `ActionDevicesLauncherRead` | `TierUnrooted` |
| `app_activities` | `ActionDevicesLauncherRead` | `TierUnrooted` |
| `app_launch` | `ActionDevicesLauncherWrite` | `TierUnrooted` |
| `app_launch_display` | `ActionDevicesLauncherWrite` | `TierShell` |
| `screen_list` | `ActionDevicesLauncherRead` | `TierShell` |
| `screen_create` | `ActionDevicesLauncherWrite` | `TierShell` |
| `screen_destroy` | `ActionDevicesLauncherWrite` | `TierShell` |
| `screen_input` | `ActionDevicesLauncherWrite` | `TierShell` |

`MinTier: TierShell` is what makes resolution refuse the screen APIs on an
unrooted device: the device never receives an allowlist entry it cannot serve.
`app_launch` is `TierUnrooted` because a normal launch is unprivileged; the
display variant is the same action at `TierShell`.

### 8.5 Routes

Under the dashboard group, mirroring the terminal block:

```go
dashboard.GET("/device/:imei/launcher/apps",
    requireScope(ActionDevicesLauncherRead, ...), launcherHandler.Apps)
dashboard.GET("/device/:imei/launcher/apps/:package/activities",
    requireScope(ActionDevicesLauncherRead, ...), launcherHandler.Activities)
dashboard.POST("/device/:imei/launcher/launch",
    requireScope(ActionDevicesLauncherWrite, ...), launcherHandler.Launch)
dashboard.GET("/device/:imei/screens",
    requireScope(ActionDevicesLauncherRead, ...), screenHandler.List)
dashboard.POST("/device/:imei/screens",
    requireScope(ActionDevicesLauncherWrite, ...), screenHandler.Create)
dashboard.DELETE("/device/:imei/screens/:screenId",
    requireScope(ActionDevicesLauncherWrite, ...), screenHandler.Destroy)
dashboard.POST("/device/:imei/screens/:screenId/input",
    requireScope(ActionDevicesLauncherWrite, ...), screenHandler.Input)
dashboard.POST("/device/:imei/screens/local-grant",
    requireScope(ActionDevicesLauncherWrite, ...), screenHandler.MintLocalGrant)
```

Launch and screen-create are dashboard writes; they get their own tight rate
limits (`LauncherLimit`, `ScreenLimit`), the same way `TerminalOpenLimit` guards a
shell.

---

## 9. Security and audit

- **Capability, not role.** Every route and every bridge API is gated by the
  server's action; the device enforces the allowlist on the token. The UI's
  disabled state is an explanation, never the enforcement point.
- **Tier is enforced twice.** The server will not mint a screen API for an
  unrooted device (`MinTier`), and the device refuses `app_launch_display` /
  `screen_create` when its mechanism is not ready. A stale allowlist cannot widen
  the device.
- **Local only.** Screen bytes and input never cross the cloud relay in v1. The
  lease is surface-scoped (`terminal` vs `screens`), so a screens socket cannot
  open a shell; the permission itself is the single `devices.launcher` action.
- **Helper key.** The helper's loopback port is AES-256-GCM sealed; the app
  generates a 32-byte key, writes it to an app-private overlay file, and passes
  only the path. The helper deletes the file once it has read it. A port scanner
  gets ciphertext it cannot open, and the helper gets no command it cannot
  authenticate.
- **No silent escalation.** Nothing here installs a package, enables a
  component, or grants a permission. `CHANGE_COMPONENT_ENABLED_STATE` is used only
  to *report* a disabled activity, not to enable it.
- **Audit.** Add `LocalAuditEvent.KIND_LAUNCH = "launch"` and
  `KIND_SCREEN = "screen"`. Record launch (`package`, `activity`, `display`,
  `tier`, `result`), screen open/close (`screenId`, `displayId`, `package`,
  `mechanism`), and every refusal. Input events are not audited individually
  (volume), but a screen open/close brackets them.
- **No recording by default.** A screen recording is a future opt-in with the same
  sensitivity as a terminal recording; it is not part of this contract.

---

## 10. Failure modes

| Code | Tier | User-facing sentence |
|:--|:--|:--|
| `tier_required` | 1 | Virtual screens need a shell (tier 2) or root (tier 3). |
| `screens_unavailable` | 2 | Wireless debugging is not connected. Enable it in Developer options. |
| `root_unavailable` | 3 | Root was not granted to the agent. |
| `screen_limit` | 2/3 | This device is already showing the maximum number of screens. |
| `display_unavailable` | 2/3 | The device refused to create a display: *<OEM sentence>* |
| `no_launcher_activity` | 1–3 | This package has no launcher activity. Open activity… to choose one. |
| `not_exported` | 2 | This activity is not exported. Launching it needs root. |
| `component_disabled` | 1–3 | This activity is disabled. |
| `permission_denied` | 1–3 | This activity requires a permission the agent does not hold. |
| `pending_user` | 1 | Sent to the device — tap the notification to open. |
| `secure_window` | 2/3 | This app blanks its content on a non-secure display (DRM). |
| `launch_failed` | 1–3 | The device refused the launch: *<am sentence>* |

`display_unavailable` and `launch_failed` carry the device's own sentence; the
console never paraphrases a platform error into a generic one.

---

## 11. Definition of done

### Device

- New handlers in `bridge/apis/`, registered in `ApiCatalogue`.
- `commands.txt` rows (`launcher_apps`, `app_activities`, `app_launch`,
  `app_launch_display`, `screen_list`, `screen_create`, `screen_destroy`,
  `screen_input`); `apis.txt` regenerated by `scripts/sync-apis-txt.py`.
- `ApiTagsTest` passes (no inert tag; every declared tag matches the server).
- The helper dex builds reproducibly and is bundled at
  `assets/screens/vyzorix-screens.jar`; a build without it reports
  `screens_unavailable`, not a crash.
- H.264 is the shipped codec; a JPEG path exists only behind the mechanism-A
  spike flag.
- Icons: `icons_request` → `Icon` frame round-trip on the local WS; a remote list
  renders a monogram and sends nothing.
- Instrumented tests: tier-1 notification launch; tier-2 `am start` on an
  exported activity; tier-2 refusal of a non-exported one; tier-3 success on the
  same; `screen_create` + `screen_destroy` on the emulator with mechanism A.
- A real-device matrix records, per OEM: mechanism A works/black, mechanism B
  works, `FLAG_SECURE` blanking, max screens.

### Server

- `resources.go`, `defaults.go`, `device_surfaces.go`, `DeviceAPICatalog` rows
  under the single `devices.launcher` resource.
- `device_surfaces_test.go` required key `launcher`, `defaults_test.go` role
  matrix, `TestNoInertTags`, `vocabulary_drift_test.go`.
- Routes + handlers + rate limits; the local-grant mint/revoke pair mirrors the
  terminal's.
- OpenAPI/orval regeneration so the console's generated hooks exist.

### Console

- `launcher` device tab; `screens` route; `useLauncherApps`,
  `useAppActivities`, `useScreens`, `useScreenStream`.
- The virtual-screen affordance is gated exactly as §4.3; a test asserts it is
  absent at tier 1 and when `launcher.write` is missing.
- The canvas decodes H.264 (WebCodecs); input maps to normalized coordinates; a
  closed socket shows a reconnect, not a frozen frame.
- Icons are fetched over the local WS and cached; remote mode falls back to a
  monogram without a failed request.
- `device-detail-tabs` / `types.ts` include `launcher`; the route is reachable
  from the launcher and the device overview.

---

## 12. Out of scope

- Cloud screen streaming and remote input (v1 is local only).
- Audio capture.
- Screen recording.
- Secure displays / DRM (`CAPTURE_SECURE_VIDEO_OUTPUT` is system-only).
- Multi-user displays (`--user` beyond the current user).
- Launching shortcuts (`ShortcutManager` / `LauncherApps` shortcuts). Activity
  Launcher lists them; this contract lists activities. Shortcuts are a v1.1
  candidate with their own permission caveat.
- iOS, desktop, or any non-Android target.

---

## 13. Decisions

Recorded 2026-12-08. These are settled, not open.

1. **Mechanism.** Mechanism B (the shell helper) is the **only capture path**;
   mechanism A cannot capture an overlay display at all (live-verified: `Invalid
   physical display ID`). A remains useful for display/launch experiments, not for
   the stream. Mechanism C is the tier-3 variant of B.
2. **Codec.** H.264 is the v1 codec. JPEG (`screencap -d`) is only the
   mechanism-A spike fallback; it is not the shipped path.
3. **One capability.** Launch and screens are one action, `devices.launcher`
   (read/write). The feature is local-mode only, so there is nothing to separate;
   `MinTier` still keeps the screen path off unrooted devices.
4. **Screen count.** 2 by default, configurable up to 4.
5. **Shortcuts.** Out of v1; `app_shortcuts` / `app_launch_shortcut` are v1.1.
6. **Icons.** Binary `Icon` frames on the local WS in v1; no base64 in JSON.
   Remote lists use a monogram because the WS is loopback-only.
