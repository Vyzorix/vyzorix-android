# Changelog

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
