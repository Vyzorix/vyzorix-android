# Changelog

## [mini 0.0.1] — 2026-12-12

The bootstrap APK: a tiny, same-package agent that installs first and then updates
itself to the full agent. It ships as `vyzorix-mini-v0.0.1.apk` alongside the full
agent in the `app-v0.2.10` release.

### Bootstrap

- New `:mini` module: `applicationId com.vyzorix.agent` (the same package as the full
  agent), `versionCode 1`, `versionName 0.0.1-mini`, `targetSdk 34`, ~12 MB, signed
  with the same release key. The full agent (higher versionCode, same key) installs
  over it as an update with data preserved.
- Tiny permission set — INTERNET, network state, wake lock, notifications, foreground
  service (`specialUse`) and request-install-packages. No SMS, calls, camera,
  location, usage access or all-files permissions, so the first install has fewer
  prompts and Play Protect has less to flag.
- Reuses `:cloud-connector` for enrollment, the WebSocket, the OTA update client and
  the push plane. It carries no container engines and no rootfs.
- First run enrolls, shows the pairing code, checks OTA and posts the standing
  "Accept install" notification. The full agent installs over it.

### Start path — the accessibility gate

- **No launcher activity.** The mini cannot be opened as an app: `MiniActivity` and
  the boot receiver were removed, and `MiniApplication` no longer starts the service.
- The full agent's enable-gate is ported under the **same component name** as the
  full agent, `com.vyzorix.agent.VyzorixAccessibilityService`. That is deliberate:
  Android keys the accessibility grant by component, so the mini → full update keeps
  it instead of revoking it. Enabling it in Settings → Accessibility posts
  **"Vyzorix is ready"** with a **Start Vyzorix** action (notification id 101,
  channel `vyzorix.mini.start`).
- The notification's `PendingIntent.getForegroundService(ACTION_START)` is the only
  way to start `MiniService`. The service cancels the prompt and posts its foreground
  notification (id 100). The gate checks `MiniService.running`, so it does not
  re-prompt an already-running agent.
- A headless app cannot request POST_NOTIFICATIONS at runtime. If notifications are
  denied, the gate shows a Toast asking the user to allow notifications and re-toggle
  the switch. The accessibility description explains that the service observes
  nothing and acts on nothing.

### Fixes

- The cloud link is built and started on a worker thread. On a slow device the
  Keystore and enroll work overran the service-start window and ANR'd.
- The foreground-service notification has its own id (100), so it no longer collides
  with `DeviceNotification` id 1 on a different channel.
- The OTA download resumes from the partial file with a `Range` request, and a
  reconnect re-offers the staged, verified APK instead of re-downloading it, so a
  restart or a cancelled install does not lose progress.
- The bootstrap build honours the documented `cloud_url` runtime override for test
  builds. With no launcher there is no in-app entry point; a test build writes the
  preference directly.

### Verified

- Installs cleanly on an Android 13 x86_64 emulator (no Play Store, so Play Protect is
  not exercised); enrolls and posts the pairing notification; OTA downloads the full
  APK and the SHA-256 matches; the full agent installs over it.
- With the gate: the accessibility service binds, the start notification appears,
  tapping Start Vyzorix starts the foreground service and the cloud link, and the
  device reconnects as the claimed device.
- Installing the full agent over the mini leaves the accessibility grant in place
  (same component name); the full agent's service is bound automatically and its
  "Not running. Tap Start Vyzorix to begin." notification replaces the mini's.
- Artifact: `vyzorix-mini-v0.0.1.apk`, 12,199,321 bytes, sha256
  `48e29cca54c59011892ae55e4fc40829dc6925b5026ede87ea4fa5587ba419b1`.

## [0.2.11] — 2026-12-12

### Accessibility
- A `MY_PACKAGE_REPLACED` receiver restores the launcher icon after an update and,
  when the accessibility grant is missing, posts "Vyzorix updated" with **Open
  accessibility** and **App info** actions (the latter for Android's "Allow
  restricted settings" step).
- The accessibility component name is stable across the mini and the full agent, so
  a grant made once is not revoked by a normal update.

### OTA updates
- A partial APK download resumes from the file with an HTTP `Range` request; a
  network drop no longer restarts from zero.
- A reconnect re-offers the staged, verified APK instead of re-downloading it, so a
  cancelled or restarted install keeps its progress and its prompt.

### Mini bootstrap
- The mini version now tracks the release (`<version>-mini`) with a versionCode
  below the full agent's (not always `0.0.1` / `1`), so published bootstrap builds
  are distinguishable. `scripts/release-apk.sh` derives both and accepts
  `--notes-file` for the release changelog.

## [0.2.10] — 2026-12-08

### Hosted apps
- Manage a device's apps from the console: start, stop, restart, expose and unexpose.
- See each app's live state, restart count, port, exposure and last exit.
- Read an app's logs and its start/stop/exit event timeline.
- Edit an app's environment and its environment apply / step-up settings; secret
  values stay read-only.
- Per-app drift is now visible: the device's telemetry app digests are compared with
  the config's artifact digest, so an app that was changed or replaced in place shows
  as drifted instead of looking healthy.
- Environment changes are folded into the signed config, so they survive the next
  config apply.

### ADB (wireless debugging)
- Enable a wireless-debugging shell from the console: `adb_shell` reports the pairing
  and connection state, and `adb_shell_set` drives pair → connect → verify in the
  background.
- `adb shell` runs as uid 2000 (tier 2): `pm`, `am`, `dumpsys`, full logcat and the
  platform shell tools, but not `/data` or the app's private tree. Root stays tier 3.
- The session toolbar has an ADB toggle, and session allowlists now include
  `adb_shell` / `adb_shell_set` so a shell-capable device is not refused by its own
  scope.
- The ADB client is bundled as an on-demand runtime asset for the device's ABI.

### Containers and Docker
- Choose the container runtime (`proot` or gVisor `runsc`) and toggle Docker inside it
  (`container_runtime` / `container_runtime_set`).
- Fail-closed: enabling `runsc` or Docker on a device that cannot run it is refused
  with the probe's own reason, instead of silently falling back to proot.
- gVisor and the Docker engine are on-demand assets, so the APK stays small; the
  opt-in Debian + podman + runsc container tier is a separate download.
- Container execution, status and restart are available over the bridge and the CLI.

### App launcher
- List and launch installed apps (`launcher_apps`, `app_launch`, `app_launch_display`).
- The package listing is bounded and paged — deliberately not the OOM-prone
  `packages_dump` that killed a low-memory device.
- The agent is headless, so a tier-1 launch posts a notification the user taps and
  answers `pending_user`; tier 2/3 starts it through the shell. No silent background
  activity start, and no false `started`.

### Virtual screens
- Create, list, inject input into and destroy per-app virtual displays
  (`screen_create`, `screen_list`, `screen_input`, `screen_destroy`, `screen_state`,
  `screen_timeout`, `display_info`).
- Virtual screens use a privileged helper (`vyzorix-screens.jar`) and are tier 2/3
  only; the console offers "Open in virtual screen" only when the device can honour it.
- The interactive console drives a screen over the local WebSocket; the APIs are for
  automation and the CLI.

### Terminal and local mode
- The terminal and file browser can run in **local mode** against the device's local
  data plane (`127.0.0.1:8765`) using a short-lived local grant and a sealed channel,
  instead of the cloud relay.
- The terminal keeps its session across page tabs and navigation, remembers the last
  device, and replays scrollback after a remount.
- Server-side output shaping for complete plain lines: logcat threadtime/time/brief
  columns and level colours, pretty-printed JSON, aligned key/value runs and token
  highlighting. ANSI and carriage-returned output pass through untouched.
- Font-size control, no phantom scrollbar, touch scrolling, Escape exits fullscreen,
  and the key bar can be shown or hidden.

### Sessions
- The absolute session lifetime is configurable.
- "Never expire" sessions are unlimited while in use and expire after 14 days without
  activity.

### Bug fixes
- Terminal output no longer renders plain after an interactive prompt's carriage
  return; the formatter no longer treats the prompt's trailing CR as a mid-line
  continuation.
- Navigating away no longer resets the terminal session (it was an unmount, not a
  socket close); the session is kept and reattached, and a closed tab now frees its
  PTY slot.
- The phantom second scrollbar and the stale scrollbar offset after a resize are
  fixed; the font size is persisted.
- Deleting or renaming a file now requires the destructive-action step-up and retries
  through the passkey/MFA/code modal.
- The CLI's first run is fast: no per-symlink `basename` forks, no per-command
  subshells, and one identity lookup.
- Diagnostics metrics are live-only when the device is online; offline shows "live
  metrics unavailable" instead of stale numbers, and history/statistics still work.
- Root detection no longer treats `test-keys` or an emulator's `su` as app-usable
  root; the report distinguishes rooted, emulator, ADB shell and shell access.
- Reattaching a live session after an app reinstall now carries the identity (user,
  name and allowlist) instead of creating an anonymous shell.
- The CLI shows subcommand formats (`bt state|ctrl`, `wdbg shell|set`) and rejects a
  bare subcommand-only name; `android-bin` prints "needs a subcommand" instead of an
  unknown-API error.
- Key bar toggle, fullscreen Escape and the trimmed CLI help are fixed.
