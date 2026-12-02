#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
ADB="${ANDROID_HOME:-$HOME/Library/Android/sdk}/platform-tools/adb"
APK="$ROOT_DIR/app/build/outputs/apk/debug/app-debug.apk"
SKIP_BUILD="${1:-}"

if [ "$SKIP_BUILD" != "--no-build" ]; then
    echo "== Building debug APK..."
    (cd "$ROOT_DIR" && ./gradlew :app:assembleDebug --no-daemon)
fi

DEV="$("$ADB" devices | awk 'NR>1 && $2=="device"{print $1}' | head -n 1)"
if [ -z "$DEV" ]; then
    echo "ERROR: 未检测到已授权的 Android 设备，请确认已插好 USB 并开启 USB 调试。" >&2
    "$ADB" devices -l
    exit 1
fi

echo "== Installing to $DEV..."
"$ADB" -s "$DEV" install -r "$APK"
echo "== Launching Code Agent..."
"$ADB" -s "$DEV" shell am start -n com.fish.codeagent/.MainActivity
echo "== Done!"
