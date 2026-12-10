#!/usr/bin/env bash
#
# Boot the test emulator with one command, and wait until it is usable.
#
# The image and flags are not free choices: this host has **no KVM** (no /dev/kvm,
# no vmx/svm), so hardware acceleration is impossible and a naive `emulator` call
# fails. What works, and what this script does:
#
#   * the `x86_64` system image (matches the host; the arm64 image refuses to boot
#     on an x86_64 host with "not supported by the QEMU2 emulator");
#   * `-accel off` explicitly;
#   * a full boot takes 1-3 minutes. That is normal here, not a hang.
#
# Usage:
#   scripts/run-emulator.sh [--avd NAME] [--install APK] [--wipe] [--fg]
#
#   --avd NAME     AVD to boot (default x86test, created by install-toolchain.sh)
#   --install APK  install this APK once booted (repeatable)
#   --wipe         discard user data first. Use it when adb install starts failing
#                  with a package-service error, which a long-lived emulator
#                  eventually does.
#   --fg           stay in the foreground (do not background the emulator)
#   --no-network   skip guest network setup (see below)
#
# Env:
#   EMULATOR_USB=1 attach emulated USB devices (QEMU xHCI + FTDI serial + storage)
#   --help
#
# ## Guest networking
#
# Software emulation never brings up the emulator's virtio-wifi, so the guest boots
# with no NIC (only `lo`). The emulator therefore gets a plain QEMU user-mode
# (slirp) NIC via `-qemu`, and after boot this script brings it up inside the guest:
# an address on slirp's 10.0.2.0/24, a netd network so apps treat it as the default,
# and DNS. netd on API 33 has no shell command to set resolvers (`ndc resolver` was
# removed), so the handful of names the device needs are resolved on the host and
# pinned in /system/etc/hosts, which is bind-mounted in and relabelled to
# system_file (netd cannot read it otherwise under SELinux).
#
# This is the sandbox's own network: slirp forwards to the host's stack, so the
# guest can reach both the host (10.0.2.2) and the internet.
#
# Env: ANDROID_HOME / ANDROID_AVD_HOME must be set — `source <prefix>/env.sh` does
# that. See scripts/install-toolchain.sh.

set -uo pipefail

AVD="x86test"
WIPE=0
FOREGROUND=0
NETWORK=1
INSTALL=()

while [[ $# -gt 0 ]]; do
  case "$1" in
    --avd)     AVD="$2"; shift 2 ;;
    --install) INSTALL+=("$2"); shift 2 ;;
    --wipe)    WIPE=1; shift ;;
    --fg)      FOREGROUND=1; shift ;;
    --no-network) NETWORK=0; shift ;;
    --help|-h) sed -n '2,30p' "$0"; exit 0 ;;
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
BOOT_TIMEOUT_S="${BOOT_TIMEOUT_S:-420}"

[[ -x "$EMULATOR" ]] || { echo "emulator not found at $EMULATOR" >&2; exit 1; }
[[ -x "$ADB" ]] || { echo "adb not found at $ADB" >&2; exit 1; }

# ------------------------------------------------------------------ guest network
# Names the device needs to reach Google/Firebase. Resolved on the host and pinned
# in the guest's hosts file, because netd offers no way to set DNS from a shell.
GUEST_DNS_NAMES=(
  firebaseinstallations.googleapis.com
  fcm.googleapis.com
  mtalk.google.com
  alt1-mtalk.google.com
  alt2-mtalk.google.com
  alt3-mtalk.google.com
  android.clients.google.com
  www.googleapis.com
  firebase-settings.crashlytics.com
  app-measurement.com
  www.google-analytics.com
  connectivitycheck.gstatic.com
  www.gstatic.com
)

configure_guest_network() {
  log "configuring guest network (slirp eth0 + DNS)"

  # google_apis images allow adb root; the default image does not, and then the
  # steps that need root simply fail and are reported below.
  "$ADB" root >/dev/null 2>&1 || true
  sleep 2
  "$ADB" wait-for-device

  if ! "$ADB" shell "ip link show eth0" >/dev/null 2>&1; then
    echo "no eth0 in the guest; start the emulator with the -qemu NIC flags" >&2
    return 1
  fi

  "$ADB" shell "
    ip link set eth0 up 2>/dev/null
    ip addr add 10.0.2.15/24 dev eth0 2>/dev/null
    ip route add default via 10.0.2.2 dev eth0 onlink 2>/dev/null
    ip rule add pref 10 from all lookup main 2>/dev/null
    ip link set eth0 mtu 1400 2>/dev/null
    ndc network create 100 2>/dev/null
    ndc network interface add 100 eth0 2>/dev/null
    ndc network route add 100 eth0 0.0.0.0/0 10.0.2.2 2>/dev/null
    ndc network default set 100 2>/dev/null
    settings put global private_dns_mode off 2>/dev/null
  " >/dev/null 2>&1 || true

  local hosts_file ip
  hosts_file="$(mktemp)"
  {
    printf '127.0.0.1 localhost\n::1 ip6-localhost\n'
    for name in "${GUEST_DNS_NAMES[@]}"; do
      ip="$(getent ahostsv4 "$name" 2>/dev/null | awk 'NR==1{print $1}')"
      [[ -n "$ip" ]] && printf '%s %s\n' "$ip" "$name"
    done
  } > "$hosts_file"

  "$ADB" push "$hosts_file" /data/local/tmp/hosts >/dev/null 2>&1
  rm -f "$hosts_file"
  "$ADB" shell "
    chcon u:object_r:system_file:s0 /data/local/tmp/hosts 2>/dev/null
    umount /system/etc/hosts 2>/dev/null
    mount --bind /data/local/tmp/hosts /system/etc/hosts
  " >/dev/null 2>&1 || true

  # Two checks that say whether it worked, rather than assuming it did.
  local host_reply
  host_reply="$("$ADB" shell "printf 'GET /health HTTP/1.0\r\n\r\n' | toybox nc -w 5 10.0.2.2 12000 2>/dev/null | head -1" | tr -d '\r')"
  if [[ "$host_reply" == HTTP/* ]]; then
    echo "guest -> host: $host_reply"
  else
    echo "guest -> host: unreachable (is the dev server up on :12000?)" >&2
  fi

  # Capture first, then match: `set -o pipefail` would otherwise return ping's
  # non-zero status (ICMP is not forwarded by slirp) even when the name resolved.
  local dns_out
  dns_out="$("$ADB" shell "ping -c 1 -W 2 fcm.googleapis.com" 2>/dev/null || true)"
  if [[ "$dns_out" == *"fcm.googleapis.com ("* ]]; then
    echo "guest DNS: resolves fcm.googleapis.com"
  else
    echo "guest DNS: fcm.googleapis.com does not resolve" >&2
  fi
}

# ------------------------------------------------------------------- already up?
if "$ADB" devices | grep -qE '^emulator-[0-9]+\s+device$'; then
  log "an emulator is already connected; reusing it"
else
  log "booting AVD $AVD (x86_64, -accel off; 1-3 minutes)"
  # The virtio-wifi stack never comes up under TCG, so ask for a classic NIC
  # instead: disable the wifi features and attach a QEMU user-mode (slirp) device.
  FLAGS=(-avd "$AVD" -no-window -no-audio -no-boot-anim
         -gpu swiftshader_indirect -no-snapshot -accel off
         -feature -Wifi -feature -VirtioWifi
         -qemu -netdev user,id=vnet0 -device virtio-net-pci,netdev=vnet0)

  # The CPU model decides which instructions the guest may execute. The emulator's
  # default (qemu64) has no AVX, so a statically linked binary whose libc contains
  # AVX/AVX2 paths dies with SIGILL. EMULATOR_CPU=max exposes the full TCG feature
  # set, which is what a real x86-64 device would have.
  if [[ -n "${EMULATOR_CPU:-}" ]]; then
    FLAGS+=(-cpu "$EMULATOR_CPU")
    echo "cpu: $EMULATOR_CPU"
  fi

  # Emulated USB devices, for exercising the USB pillar without hardware.
  #
  # QEMU can put real USB devices on the guest's bus: `usb-serial` is an FTDI
  # FT232R (0403:6001), and `usb-storage` is a mass-storage stick. To the guest
  # they are ordinary devices — the kernel enumerates them, UsbManager lists them,
  # and openDevice()/claimInterface()/bulkTransfer() behave as on a phone. That is
  # what makes the USB owner process testable in CI.
  if [[ "${EMULATOR_USB:-0}" == 1 ]]; then
    FLAGS+=(
      # UHCI, not xHCI: the goldfish kernel registers ehci/ohci/uhci but has no
      # xhci_hcd, so an xHCI controller is visible on the PCI bus and never binds.
      -device piix3-usb-uhci,id=uhci
      -chardev socket,id=usbser0,host=127.0.0.1,port=5556,server=on,wait=off
      -device usb-serial,chardev=usbser0,bus=uhci.0
      # Control device: if the tablet appears but the serial does not, the bus is
      # fine and the serial model is the problem; if neither appears, the bus is.
      -device usb-tablet,bus=uhci.0
    )
    echo "usb: emulated FTDI serial (0403:6001) on uhci"
  fi
  [[ "$WIPE" == 1 ]] && FLAGS+=(-wipe-data)

  if [[ "$FOREGROUND" == 1 ]]; then
    "$EMULATOR" "${FLAGS[@]}"
    exit 0
  fi

  mkdir -p "${VYZORIX_TC:-/tmp}/logs"
  LOG="${VYZORIX_TC:-/tmp}/logs/emulator-$AVD.log"
  nohup "$EMULATOR" "${FLAGS[@]}" > "$LOG" 2>&1 &
  echo "emulator pid $! (log: $LOG)"
fi

# ------------------------------------------------------------------- wait for boot
log "waiting for the device to come up"
"$ADB" wait-for-device

deadline=$(( SECONDS + BOOT_TIMEOUT_S ))
until [[ "$("$ADB" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == "1" ]]; do
  if (( SECONDS >= deadline )); then
    echo "device did not finish booting in ${BOOT_TIMEOUT_S}s" >&2
    echo "see ${VYZORIX_TC:-/tmp}/logs/emulator-$AVD.log" >&2
    exit 1
  fi
  sleep 5
done

# boot_completed flips a moment before the package service can accept installs, and
# Gradle's device discovery races the adb server; give both a beat.
"$ADB" shell input keyevent 82 >/dev/null 2>&1 || true
sleep 5

log "booted"
"$ADB" devices
printf 'android %s, abi %s\n' \
  "$("$ADB" shell getprop ro.build.version.sdk | tr -d '\r')" \
  "$("$ADB" shell getprop ro.product.cpu.abi | tr -d '\r')"

[[ "$NETWORK" == 1 ]] && configure_guest_network

for apk in "${INSTALL[@]:-}"; do
  [[ -n "$apk" ]] || continue
  log "installing $apk"
  "$ADB" install -r -t "$apk" || echo "install failed: $apk" >&2
done

log "ready"
cat <<EOF

Run the instrumented suite:
  ./gradlew :app:connectedDebugAndroidTest -ProotfsAbi=x86_64
  ./gradlew :android-core:connectedDebugAndroidTest

Watch logs:
  $ADB logcat

Stop:
  $ADB emu kill
EOF
