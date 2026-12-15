#!/usr/bin/env bash
#
# Boot N emulators on one host, install an APK into each, and prove it launches.
#
# This is scripts/run-emulator.sh for a farm: the same image and flags, repeated on
# consecutive ports, with a per-device install and a per-device verdict. It exists
# because "did the APK install and start" is a different question from "did the
# tests pass", and it is the one CI can answer without an instrumented suite.
#
#   scripts/run-emulator-farm.sh --apk app/build/outputs/apk/debug/app-debug.apk
#
# Usage:
#   --count N        how many emulators (default 4)
#   --apk PATH       APK to install into every device (repeatable)
#   --api N          system image API level (default 33)
#   --tag TAG        system image tag, e.g. default / google_apis (default default)
#   --abi ABI        system image ABI (default x86_64)
#   --avd-prefix P   AVD name prefix; devices are P0..P(N-1) (default lab)
#   --wipe           discard user data before booting
#   --keep           leave the emulators running instead of killing them
#   --help
#
# Env: ANDROID_HOME must be set (sdkmanager/avdmanager/adb/emulator live under it).
#      LAB_RESULTS (default ./lab-results) receives screenshots, logcat and a summary.
#      BOOT_TIMEOUT_S (default 1200) is per device.
#
# Acceleration is detected, not assumed. GitHub's ubuntu runners expose /dev/kvm;
# the dev sandbox this repo was written in does not. Both work, but the second one
# boots under TCG and is several times slower, which is why the timeout is generous.

set -uo pipefail

COUNT=4
API=33
TAG=default
ABI=x86_64
AVD_PREFIX=lab
WIPE=0
KEEP=0
APKS=()

while [[ $# -gt 0 ]]; do
  case "$1" in
    --count)       COUNT="$2"; shift 2 ;;
    --apk)         APKS+=("$2"); shift 2 ;;
    --api)         API="$2"; shift 2 ;;
    --tag)         TAG="$2"; shift 2 ;;
    --abi)         ABI="$2"; shift 2 ;;
    --avd-prefix)  AVD_PREFIX="$2"; shift 2 ;;
    --wipe)        WIPE=1; shift ;;
    --keep)        KEEP=1; shift ;;
    --help|-h)     sed -n '2,30p' "$0"; exit 0 ;;
    *) echo "unknown argument: $1 (try --help)" >&2; exit 2 ;;
  esac
done

log() { printf '\n=== %s\n' "$*"; }

if [[ -z "${ANDROID_HOME:-}" ]]; then
  echo "ANDROID_HOME is not set. Source the toolchain env first:" >&2
  echo "  source \${VYZORIX_TC:-/workspace/toolchain}/env.sh" >&2
  exit 1
fi

ADB="$ANDROID_HOME/platform-tools/adb"
EMULATOR="$ANDROID_HOME/emulator/emulator"
LAB_RESULTS="${LAB_RESULTS:-$PWD/lab-results}"
BOOT_TIMEOUT_S="${BOOT_TIMEOUT_S:-1200}"
IMAGE="system-images;android-$API;$TAG;$ABI"
PACKAGE="com.vyzorix.agent"
LAUNCH="com.vyzorix.agent/.LauncherAlias"

[[ -x "$EMULATOR" ]] || { echo "emulator not found at $EMULATOR" >&2; exit 1; }
[[ -x "$ADB" ]] || { echo "adb not found at $ADB" >&2; exit 1; }
for apk in "${APKS[@]:-}"; do
  [[ -n "$apk" ]] || continue
  [[ -f "$apk" ]] || { echo "APK not found: $apk" >&2; exit 1; }
done

mkdir -p "$LAB_RESULTS"

# ------------------------------------------------------------------ acceleration
# /dev/kvm is group-owned and not writable by default; the CI workflow adds a udev
# rule. Decide on the flag from what is actually usable, so the same script runs on
# a KVM host and on the KVM-less sandbox.
if [[ -e /dev/kvm ]] && { [[ -r /dev/kvm ]] || [[ -w /dev/kvm ]]; }; then
  ACCEL_FLAGS=(-accel on)
  ACCEL_NAME=kvm
else
  ACCEL_FLAGS=(-accel off)
  ACCEL_NAME=tcg
fi
log "acceleration: $ACCEL_NAME (count=$COUNT, image=$IMAGE)"
env | grep -i '^ANDROID' | sort || true

# avdmanager and the emulator do not search the same directories: avdmanager honours
# ANDROID_SDK_HOME/.android while the emulator looks in ANDROID_SDK_HOME/avd. Pin one
# location for both instead of depending on which tool's default wins.
AVD_HOME="${ANDROID_AVD_HOME:-$HOME/.android/avd}"
mkdir -p "$AVD_HOME"
export ANDROID_AVD_HOME="$AVD_HOME"
log "AVD home: $AVD_HOME"

# ------------------------------------------------------------------ one-time setup
sdkmanager_bin="$(command -v sdkmanager || true)"
avdmanager_bin="$(command -v avdmanager || true)"
[[ -n "$sdkmanager_bin" ]] || sdkmanager_bin="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
[[ -n "$avdmanager_bin" ]] || avdmanager_bin="$ANDROID_HOME/cmdline-tools/latest/bin/avdmanager"

log "installing $IMAGE"
# Not `yes |`: with pipefail the SIGPIPE that kills `yes` when sdkmanager exits is
# reported as a failed install. Licences are accepted by setup-android in CI, and by
# scripts/install-toolchain.sh locally.
"$sdkmanager_bin" --sdk_root="$ANDROID_HOME" --install "$IMAGE" >/dev/null </dev/null || {
  echo "sdkmanager failed for $IMAGE" >&2; exit 1; }

serial_for() { echo "emulator-$((5554 + 2 * $1))"; }

# ------------------------------------------------------------------ boot
declare -A PIDS

for i in $(seq 0 $((COUNT - 1))); do
  avd="$AVD_PREFIX$i"
  port=$((5554 + 2 * i))
  log "creating AVD $avd on port $port"
  # Here-string, not `echo |`: with pipefail a SIGPIPE on `echo` would be reported as
  # a failed create. Output is kept so a failure says why instead of just "failed".
  if ! avd_out=$("$avdmanager_bin" create avd -n "$avd" -k "$IMAGE" -d pixel --force 2>&1 <<<"no"); then
    echo "avdmanager create failed for $avd:" >&2
    printf '%s\n' "$avd_out" >&2
    exit 1
  fi

  # If the emulator cannot see what avdmanager just wrote, follow the .ini rather
  # than guessing which directory won.
  if ! "$EMULATOR" -list-avds 2>/dev/null | grep -qx "$avd"; then
    ini=$(find "$HOME" "$ANDROID_HOME" "${ANDROID_SDK_HOME:-/nonexistent}" \
            -maxdepth 4 -name "$avd.ini" 2>/dev/null | head -1)
    if [[ -n "$ini" ]]; then
      export ANDROID_AVD_HOME="$(dirname "$ini")"
      echo "  avdmanager wrote to $ANDROID_AVD_HOME; pointing the emulator there"
    else
      echo "avdmanager reported success but no $avd.ini exists:" >&2
      printf '%s\n' "$avd_out" >&2
      ls -la "$AVD_HOME" >&2 || true
      exit 1
    fi
  fi

  # API 30+ images want ~2 GB of guest RAM to boot; the older ones are happy with
  # less, and on a 16 GB runner the difference is what decides how many fit.
  if (( API >= 30 )); then MEMORY=2048; else MEMORY=1536; fi

  FLAGS=(-avd "$avd" -port "$port" -no-window -no-audio -no-boot-anim
         -gpu swiftshader_indirect -no-snapshot -cores 1 -memory "$MEMORY"
         "${ACCEL_FLAGS[@]}")
  [[ "$WIPE" == 1 ]] && FLAGS+=(-wipe-data)

  "$EMULATOR" "${FLAGS[@]}" >"$LAB_RESULTS/emulator-$i.log" 2>&1 &
  PIDS[$i]=$!
  echo "  pid ${PIDS[$i]}  log $LAB_RESULTS/emulator-$i.log"
done

# ------------------------------------------------------------------ wait
log "waiting for $COUNT devices (timeout ${BOOT_TIMEOUT_S}s each)"
deadline=$(( SECONDS + BOOT_TIMEOUT_S ))
for i in $(seq 0 $((COUNT - 1))); do
  serial=$(serial_for "$i")
  while :; do
    if ! kill -0 "${PIDS[$i]}" 2>/dev/null; then
      echo "emulator $i exited before booting; last 40 log lines:" >&2
      tail -40 "$LAB_RESULTS/emulator-$i.log" >&2
      exit 1
    fi
    if [[ "$("$ADB" -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == "1" ]]; then
      echo "  $serial booted"
      break
    fi
    if (( SECONDS >= deadline )); then
      echo "$serial did not finish booting in ${BOOT_TIMEOUT_S}s" >&2
      tail -40 "$LAB_RESULTS/emulator-$i.log" >&2
      exit 1
    fi
    sleep 5
  done
done

# boot_completed flips before the package service accepts installs.
sleep 10

# ------------------------------------------------------------------ install + prove
failures=0
SUMMARY="$LAB_RESULTS/summary.txt"
: >"$SUMMARY"

for i in $(seq 0 $((COUNT - 1))); do
  serial=$(serial_for "$i")
  name="device-$i ($serial)"
  {
    printf 'device %s\n' "$serial"
    printf '  sdk   %s\n' "$("$ADB" -s "$serial" shell getprop ro.build.version.sdk | tr -d '\r')"
    printf '  abi   %s\n' "$("$ADB" -s "$serial" shell getprop ro.product.cpu.abi | tr -d '\r')"
  } | tee -a "$SUMMARY"

  "$ADB" -s "$serial" shell settings put global window_animation_scale 0 >/dev/null 2>&1 || true
  "$ADB" -s "$serial" shell settings put global transition_animation_scale 0 >/dev/null 2>&1 || true
  "$ADB" -s "$serial" shell settings put global animator_duration_scale 0 >/dev/null 2>&1 || true

  for apk in "${APKS[@]:-}"; do
    [[ -n "$apk" ]] || continue
    log "installing $(basename "$apk") on $serial"
    # Captured, not piped: `install | grep -q` would let grep exit early and turn a
    # successful install into a SIGPIPE failure.
    install_out=$("$ADB" -s "$serial" install -r -t "$apk" 2>&1)
    printf '%s\n' "$install_out" | sed 's/^/  /' | tee -a "$SUMMARY"
    if ! grep -q 'Success' <<<"$install_out"; then
      echo "  INSTALL FAILED on $serial" | tee -a "$SUMMARY"
      failures=$((failures + 1))
      continue
    fi

    if ! "$ADB" -s "$serial" shell pm list packages 2>/dev/null | grep -q "package:$PACKAGE"; then
      echo "  $PACKAGE missing after install on $serial" | tee -a "$SUMMARY"
      failures=$((failures + 1))
      continue
    fi

    version=$("$ADB" -s "$serial" shell dumpsys package "$PACKAGE" 2>/dev/null \
      | grep -m1 versionName | tr -d '\r' | sed 's/^ *//')
    printf '  installed %s\n' "$version" | tee -a "$SUMMARY"

    log "launching $LAUNCH on $serial"
    start=$("$ADB" -s "$serial" shell am start -W -n "$LAUNCH" 2>&1 | tr -d '\r')
    printf '%s\n' "$start" | sed 's/^/  /' | tee -a "$SUMMARY"
    if ! grep -q 'Status: ok' <<<"$start"; then
      echo "  LAUNCH FAILED on $serial" | tee -a "$SUMMARY"
      failures=$((failures + 1))
    fi

    sleep 5
    crash=$("$ADB" -s "$serial" logcat -d -b crash 2>/dev/null | tr -d '\r')
    if [[ -n "$crash" ]]; then
      echo "  CRASH on $serial:" | tee -a "$SUMMARY"
      printf '%s\n' "$crash" | head -40 | sed 's/^/    /' | tee -a "$SUMMARY"
      printf '%s\n' "$crash" >"$LAB_RESULTS/crash-$i.txt"
      failures=$((failures + 1))
    fi

    "$ADB" -s "$serial" exec-out screencap -p >"$LAB_RESULTS/screen-$i.png" 2>/dev/null || true
    "$ADB" -s "$serial" logcat -d >"$LAB_RESULTS/logcat-$i.txt" 2>/dev/null || true
  done
  echo | tee -a "$SUMMARY"
done

# ------------------------------------------------------------------ teardown
if [[ "$KEEP" == 1 ]]; then
  log "leaving $COUNT emulators running (--keep)"
  printf 'emulators left running: %s\n' "$(seq -s ' ' 0 $((COUNT - 1)))"
else
  log "stopping emulators"
  for i in $(seq 0 $((COUNT - 1))); do
    "$ADB" -s "$(serial_for "$i")" emu kill >/dev/null 2>&1 || true
  done
fi

log "summary"
cat "$SUMMARY"

if (( failures > 0 )); then
  echo "FAILED: $failures problem(s) across $COUNT device(s)" >&2
  exit 1
fi
echo "OK: $COUNT device(s) booted, installed and launched $PACKAGE"
