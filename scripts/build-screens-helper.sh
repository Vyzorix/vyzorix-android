#!/usr/bin/env bash
#
# Builds the `app_process` screen helper and bundles it into the APK's assets.
#
# The helper is the only way to capture a virtual display: `screenrecord` and
# `screencap` accept only *physical* display ids, and a per-app screen is a virtual
# display. It runs as uid 2000 via `app_process`, which is where the display,
# capture and input permissions live.
#
#   screens-helper/src/.../Main.java  ->  app/src/main/assets/screens/vyzorix-screens.jar
#
# The jar contains one `classes.dex`; the app pushes it to /data/local/tmp and runs
#   CLASSPATH=<jar> app_process /system/bin com.vyzorix.screens.helper.Main
#
# Requires ANDROID_HOME (source /workspace/toolchain/env.sh).

set -euo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
[[ -n "$SDK" ]] || { echo "ANDROID_HOME is not set; source the toolchain env first" >&2; exit 1; }

PLATFORM="$SDK/platforms/android-34/android.jar"
D8="$SDK/build-tools/34.0.0/d8"
[[ -f "$PLATFORM" ]] || { echo "missing $PLATFORM" >&2; exit 1; }
[[ -x "$D8" ]] || { echo "missing $D8" >&2; exit 1; }

OUT="$REPO/build/screens-helper"
rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/dex" "$REPO/app/src/main/assets/screens"

echo "== javac"
javac -source 8 -target 8 -classpath "$PLATFORM" -d "$OUT/classes" \
  $(find "$REPO/screens-helper/src" -name '*.java')

echo "== d8"
"$D8" --lib "$PLATFORM" --min-api 26 --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class')

echo "== jar"
( cd "$OUT/dex" && jar cf "$OUT/vyzorix-screens.jar" classes.dex )

cp "$OUT/vyzorix-screens.jar" "$REPO/app/src/main/assets/screens/vyzorix-screens.jar"
ls -lh "$REPO/app/src/main/assets/screens/vyzorix-screens.jar"
