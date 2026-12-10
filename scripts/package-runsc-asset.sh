#!/usr/bin/env bash
#
# Package a built gVisor tree into the on-demand `runsc-<abi>.tar.gz` asset.
#
# The binaries come from the fork (`VinnsEdesigner/gvisor`), built for the target
# ABI. This script only lays them out where the app's installer expects them —
# `/usr/lib/vyzorix/runsc/runsc` plus `gvisor-bin/` — and packs them reproducibly so
# the checksum published beside them is stable.
#
# Usage:
#   scripts/package-runsc-asset.sh --arch arm64 --bin-dir DIR [--out DIR]
#   scripts/package-runsc-asset.sh --arch x86_64 --bin-dir DIR [--out DIR]
#
# `--bin-dir` holds `runsc` and `gvisor-bin/{gvisor_sentry,gvisor-sentry-prewarmer,
# runsc-fd-parking,gvisor-proc-umounter}`.
set -euo pipefail
# The archive is extracted as root by the tier build and as the app uid on a device.
# The directories must be world-traversable either way; a 0700 directory from the
# build's umask would make runsc invisible to the container.
umask 022

ARCH=""
BIN_DIR=""
OUT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/debian-container/rootfs/dist"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --arch)    ARCH="$2"; shift 2 ;;
    --bin-dir) BIN_DIR="$2"; shift 2 ;;
    --out)     OUT="$2"; shift 2 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done

case "$ARCH" in
  arm64|x86_64) ;;
  *) echo "--arch must be arm64 or x86_64" >&2; exit 2 ;;
esac
[[ -n "$BIN_DIR" && -d "$BIN_DIR" ]] || { echo "--bin-dir must be a directory" >&2; exit 2; }
[[ -x "$BIN_DIR/runsc" ]] || { echo "$BIN_DIR/runsc is missing or not executable" >&2; exit 2; }
for name in gvisor_sentry gvisor-sentry-prewarmer runsc-fd-parking gvisor-proc-umounter; do
  [[ -f "$BIN_DIR/gvisor-bin/$name" ]] || { echo "$BIN_DIR/gvisor-bin/$name is missing" >&2; exit 2; }
done

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
# The archive's `./` entry carries the work dir's mode; extracting it as root over a
# staged rootfs would chmod that rootfs root to 0700. Keep it 0755.
chmod 0755 "$work"
install -d -m 0755 "$work/usr/lib/vyzorix/runsc/gvisor-bin"
install -m 0755 "$BIN_DIR/runsc" "$work/usr/lib/vyzorix/runsc/runsc"
for f in "$BIN_DIR"/gvisor-bin/*; do
  install -m 0755 "$f" "$work/usr/lib/vyzorix/runsc/gvisor-bin/"
done

mkdir -p "$OUT"
asset="$OUT/runsc-$ARCH.tar.gz"
tar --numeric-owner --owner=0 --group=0 --mtime=@0 --sort=name \
  -czf "$asset" -C "$work" .
echo "wrote $asset ($(stat -c %s "$asset") bytes)"
