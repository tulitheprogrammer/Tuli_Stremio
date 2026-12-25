#!/usr/bin/env bash
# verify-server-smoke.sh — Phase 2 exit-gate smoke test for the Android libstream_server.so.
#
# Host-side checks always run (ELF machine, stripping, JNI symbols). When an Android device or
# emulator is attached, the script pushes a debug APK (or builds/reuses one) and runs the JNI
# smoke test on-device through `am instrument` / adb shell:
#   startServerNative -> GET /settings on 127.0.0.1:11470 -> stopServerNative -> port closed.
#
# Usage:
#   scripts/verify-server-smoke.sh [--abi arm64-v8a|x86_64|armeabi-v7a] [--apk <debug.apk>] [--adb]
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source=../pins.env
source "$ROOT/pins.env"

ABI="arm64-v8a"
APK=""
USE_ADB=0
while [ $# -gt 0 ]; do
  case "$1" in
    --abi) shift; ABI="${1:-arm64-v8a}" ;;
    --apk) shift; APK="${1:-}" ;;
    --adb) USE_ADB=1 ;;
    -h|--help) sed -n '2,12p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "verify-server-smoke: unknown argument $1" >&2; exit 2 ;;
  esac
  shift
done

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/.local/share/tuli-android-sdk}}"
NDK_READELF="$(find "$SDK"/ndk -name llvm-readelf \( -type f -o -type l \) 2>/dev/null | head -1 || true)"
SO="$ROOT/android/app/src/main/jniLibs/$ABI/libstream_server.so"
[ -f "$SO" ] || { echo "missing $SO — run scripts/build-server-android.sh first" >&2; exit 1; }
echo "== host-side ELF/JNI checks for $ABI ($(du -h "$SO" | awk '{print $1}'))"
[ -n "$NDK_READELF" ] || { echo "llvm-readelf not found (set ANDROID_HOME with an NDK)" >&2; exit 1; }
MACHINE="$("$NDK_READELF" -h "$SO" | awk '/Machine:/{print; exit}')"
SYMS="$("$NDK_READELF" --dyn-syms -W "$SO" | awk '/Java_com_stremio_mobile_server_JniStreamingServerController_/{n++} END{print n+0}')"
SYMTAB="$("$NDK_READELF" -S "$SO" | awk '/\.symtab/{n++} END{print n+0}')"
echo "  machine:$MACHINE"
echo "  jni_exports=$SYMS symtab_present=$SYMTAB"
[ "$SYMS" -ge 3 ] || { echo "FAIL: fewer than 3 JNI exports" >&2; exit 1; }
case "$ABI" in
  arm64-v8a) echo "$MACHINE" | grep -q AArch64 || { echo "FAIL: not AArch64" >&2; exit 1; } ;;
  x86_64) echo "$MACHINE" | grep -q X86-64 || { echo "FAIL: not X86-64" >&2; exit 1; } ;;
  armeabi-v7a) echo "$MACHINE" | grep -q ARM || { echo "FAIL: not ARM" >&2; exit 1; } ;;
  *) echo "unknown ABI: $ABI" >&2; exit 2 ;;
esac
# Dynamic dependencies: the librqbit build must not link libc++/libtorrent/openssl shared libs.
NEEDED="$("$NDK_READELF" -d "$SO" | awk '/NEEDED/{print $NF}' | tr '\n' ' ')"
echo "  NEEDED: $NEEDED"
# libc++_shared.so is expected (C++ code in the openssl-src vendored build) and is staged next
# to the library in jniLibs/<abi>/; any other non-system shared dependency is a failure.
echo "$NEEDED" | grep -Fq "libc++_shared.so" || { echo "FAIL: expected NEEDED libc++_shared.so" >&2; exit 1; }
for bad in libtorrent-rasterbar.so libssl.so libcrypto.so; do
  echo "$NEEDED" | grep -q "$bad" && { echo "FAIL: unexpected shared dependency $bad" >&2; exit 1; }
done
[ -f "$ROOT/android/app/src/main/jniLibs/$ABI/libc++_shared.so" ] || { echo "FAIL: libc++_shared.so not staged for $ABI" >&2; exit 1; }
echo "  OK host-side checks"

if [ "$USE_ADB" != "1" ]; then
  echo "(pass --adb to run the on-device smoke test; requires a connected device/emulator)"
  exit 0
fi

ADB="$SDK/platform-tools/adb"
[ -x "$ADB" ] || ADB="$(command -v adb || true)"
[ -n "$ADB" ] || { echo "adb not found" >&2; exit 1; }
DEVS="$("$ADB" devices | awk 'NR>1 && $2=="device"' | wc -l | tr -d ' ')"
[ "$DEVS" != "0" ] || { echo "no device/emulator connected" >&2; exit 1; }
if [ -z "$APK" ]; then
  APK="$ROOT/android/app/build/outputs/apk/debug/app-$ABI-debug.apk"
  [ -f "$APK" ] || APK="$ROOT/android/app/build/outputs/apk/debug/app-universal-debug.apk"
fi
[ -f "$APK" ] || { echo "debug APK not found (build :app:assembleDebug first)" >&2; exit 1; }

echo "== on-device JNI smoke test"
"$ADB" install -r -t "$APK" >/dev/null
PKG="$("$ADB" shell pm list packages | grep -E 'com\.stremio\.mobile(\.debug)?$' | head -1 | sed 's/package://' | tr -d '\r')"
[ -n "$PKG" ] || { echo "FAIL: package not installed" >&2; exit 1; }
echo "  target package: $PKG"
# Run the instrumented StreamingServerInstrumentedTest (JNI start/stop + readiness + service).
"$ADB" shell am instrument -w -e class com.stremio.mobile.StreamingServerInstrumentedTest "$PKG/androidx.test.runner.AndroidJUnitRunner" \
  | tee /tmp/tuli-instrument-smoke.log
grep -q "OK (" /tmp/tuli-instrument-smoke.log || { echo "FAIL: instrumentation reported failures" >&2; exit 1; }
FAILS="$(grep -c "FAILURES!!!" /tmp/tuli-instrument-smoke.log || true)"
[ "${FAILS:-0}" = "0" ] || { echo "FAIL: instrumentation failures" >&2; exit 1; }
echo "  OK on-device JNI smoke test (start -> 127.0.0.1:11470 responds -> stop)"
