#!/usr/bin/env bash
# verify-apk.sh — audit a built Tuli Stremio APK:
#   1. manifest permission audit (allowlist; any telemetry/ad SDK permission fails)
#   2. native library ABI check (jniLibs/<abi>/libstream_server.so for the right ABIs, JNI symbols)
#   3. forbidden-class / telemetry SDK audit via dexdump (Firebase, PostHog, Sentry, Facebook, GMS ads)
#   4. aapt2 badging check (package id, version, min/target sdk, label, launchable activity)
#   5. optional ADB install / start server / readiness probe / stop smoke test (--adb)
#
# Usage:
#   scripts/verify-apk.sh <apk> [--adb] [--serial <id>] [--allow-debug-id]
#   scripts/verify-apk.sh --all android/app/build/outputs/apk/release
#
# Environment:
#   ANDROID_HOME / ANDROID_SDK_ROOT (or ~/.local/share/tuli-android-sdk, ~/Library/Android/sdk)
#   ANDROID_SERIAL for --adb, or pass --serial
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source=../pins.env
source "$ROOT/pins.env"

die()  { echo "verify-apk: ERROR: $*" >&2; exit 1; }
note() { echo "== $*"; }

APK=""
ADB=0
ADB_SERIAL="${ANDROID_SERIAL:-}"
ALLOW_DEBUG_ID=0
APK_DIR=""
while [ $# -gt 0 ]; do
  case "$1" in
    --adb) ADB=1 ;;
    --serial) shift; ADB_SERIAL="${1:-}" ;;
    --allow-debug-id) ALLOW_DEBUG_ID=1 ;;
    --all) shift; APK_DIR="${1:-}" ;;
    -h|--help) sed -n '2,20p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    -*) die "unknown option $1" ;;
    *) APK="$1" ;;
  esac
  shift
done

# --- locate SDK tools ---------------------------------------------------------------------
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK" ]; then
  for c in "$HOME/.local/share/tuli-android-sdk" "$HOME/Library/Android/sdk"; do [ -d "$c" ] && SDK="$c" && break; done
fi
[ -n "$SDK" ] && [ -d "$SDK" ] || die "Android SDK not found (set ANDROID_HOME)"
BT="$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1 || true)"
[ -n "$BT" ] || die "build-tools not found in $SDK"
AAPT2="$BT/aapt2"
ZIPALIGN="$BT/zipalign"
APKSIGNER="$BT/apksigner"
DEXDUMP="$BT/dexdump"
for t in "$AAPT2" "$ZIPALIGN" "$APKSIGNER" "$DEXDUMP"; do [ -x "$t" ] || die "missing tool: $t"; done
NDK_READELF=""
for n in "$SDK"/ndk/*; do [ -d "$n" ] && NDK_READELF="$(find "$n" -name llvm-readelf -type l -o -name llvm-readelf -type f 2>/dev/null | head -1)" && break; done
UNZIP="${UNZIP:-unzip}"

FAIL=0
fail() { echo "  FAIL: $*" >&2; FAIL=1; }
ok()   { echo "  ok:   $*"; }

check_apk() {
  local apk="$1"
  FAIL=0
  [ -f "$apk" ] || die "APK not found: $apk"
  note "Auditing $(basename "$apk") ($(du -h "$apk" | awk '{print $1}'))"

  local tmp; tmp="$(mktemp -d)"
  # shellcheck disable=SC2064
  trap "rm -rf '$tmp'" RETURN

  # ---- 1. badging ----
  "$AAPT2" dump badging "$apk" > "$tmp/badging.txt" 2>"$tmp/badging.err" || { cat "$tmp/badging.err" >&2; fail "aapt2 dump badging failed"; return; }
  local pkg_line pkg vercode vername min_sdk target_sdk
  pkg_line="$(awk '/^package:/{print; exit}' "$tmp/badging.txt")"
  pkg="$(printf '%s\n' "$pkg_line" | sed -E "s/.* name='([^']+)'.*/\1/")"
  vercode="$(printf '%s\n' "$pkg_line" | sed -E "s/.* versionCode='([^']+)'.*/\1/")"
  vername="$(printf '%s\n' "$pkg_line" | sed -E "s/.* versionName='([^']+)'.*/\1/")"
  min_sdk="$(awk -F"'" '/^minSdkVersion:/{print $2; exit}' "$tmp/badging.txt")"
  target_sdk="$(awk -F"'" '/^targetSdkVersion:/{print $2; exit}' "$tmp/badging.txt")"
  ok "package=$pkg versionName=$vername versionCode=$vercode minSdk=$min_sdk targetSdk=$target_sdk"
  case "$pkg" in
    com.stremio.mobile) ;;
    com.stremio.mobile.debug) [ "$ALLOW_DEBUG_ID" = "1" ] || fail "debug applicationId ($pkg) without --allow-debug-id"; [ "$ALLOW_DEBUG_ID" = "1" ] && ok "debug applicationId accepted" ;;
    *) fail "unexpected package id: $pkg" ;;
  esac
  [ "$min_sdk" = "$MIN_SDK" ] || fail "minSdk is $min_sdk, expected $MIN_SDK"
  [ "$target_sdk" = "$SDK_TARGET" ] || fail "targetSdk is $target_sdk, expected $SDK_TARGET"
  grep -q "launchable-activity: name='com.stremio.mobile.MainActivity'" "$tmp/badging.txt" \
    && ok "launchable activity: com.stremio.mobile.MainActivity" || fail "MainActivity is not the launchable activity"
  grep -q "application-label:'Tuli Stremio'" "$tmp/badging.txt" && ok "label: Tuli Stremio" || fail "unexpected app label"

  # ---- 2. permissions ----
  # Allowed normal permissions plus our foreground-service set. Anything else is a failure
  # unless explicitly reviewed and listed here.
  local allowed_re
  allowed_re='^(android\.permission\.(INTERNET|ACCESS_NETWORK_STATE|FOREGROUND_SERVICE|FOREGROUND_SERVICE_MEDIA_PLAYBACK|POST_NOTIFICATIONS|WAKE_LOCK|ACCESS_WIFI_STATE|CHANGE_WIFI_MULTICAST_STATE|RECEIVE_BOOT_COMPLETED|MODIFY_AUDIO_SETTINGS|READ_MEDIA_VIDEO|READ_EXTERNAL_STORAGE|READ_MEDIA_IMAGES)|com\.stremio\.mobile(\.debug)?\.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION)$'
  grep -oE "uses-permission: name='[^']+'" "$tmp/badging.txt" | sed -E "s/.*name='([^']+)'/\1/" | sort -u > "$tmp/perms.txt"
  local p
  while IFS= read -r p; do
    [ -z "$p" ] && continue
    if [[ "$p" =~ $allowed_re ]]; then
      ok "permission allowed: $p"
    else
      fail "unexpected permission in manifest: $p"
    fi
  done < "$tmp/perms.txt"
  echo "  (total permissions: $(wc -l < "$tmp/perms.txt" | tr -d ' '))"

  # ---- 2b. web asset payload ----
  # aapt2 silently drops asset paths whose components start with '_' or '.'; verify the
  # injected runtime layer actually landed in the APK (this regressed once with _tuli/).
  "$UNZIP" -l "$apk" > "$tmp/assetlist.txt"
  for required in assets/web/index.html assets/web/tuli/config.js assets/web/tuli/bridge.js assets/web/tuli/qrlogin.js assets/web/tuli/tvremote.js assets/web/manifest.sha256; do
    if awk '{print $4}' "$tmp/assetlist.txt" | grep -qx "$required"; then
      ok "web asset present: $required"
    else
      fail "web asset missing from APK: $required (aapt2 drops '_'/'.'-prefixed asset paths; check scripts/build-web-assets.sh)"
    fi
  done
  if awk '{print $4}' "$tmp/assetlist.txt" | grep -q "assets/web/service-worker.js$"; then
    fail "service-worker.js is packaged in the APK"
  fi
  local wasm_in_apk
  wasm_in_apk="$(awk '{print $4}' "$tmp/assetlist.txt" | grep -c "assets/web/.*\.wasm$" || true)"
  [ "${wasm_in_apk:-0}" -ge 1 ] && ok "core WASM bridge present in assets ($wasm_in_apk .wasm)" || fail "no .wasm under assets/web in APK"

  # ---- 3. native libraries inside the APK ----
  "$UNZIP" -l "$apk" > "$tmp/ziplist.txt"
  grep -E 'lib/.*\.so$' "$tmp/ziplist.txt" | awk '{print $4}' | sort > "$tmp/sos.txt"
  local abis_in_apk
  abis_in_apk="$(sed -E 's|^lib/([^/]+)/.*|\1|' "$tmp/sos.txt" | sort -u | tr '\n' ' ')"
  ok "ABIs present: $abis_in_apk"
  # Every non-universal split must carry exactly the one ABI its lib/ folder holds, and the
  # universal APK must contain all three compiled ABIs (arm64-v8a primary, x86_64, armeabi-v7a).
  local abi_count; abi_count="$(printf '%s\n' $abis_in_apk | sed '/^$/d' | wc -l | tr -d ' ')"
  if [ "$abi_count" = "1" ]; then
    ok "single-ABI split: $abis_in_apk"
  else
    for abi in $abis_in_apk; do
      case "$abi" in
        arm64-v8a|x86_64|armeabi-v7a) ok "multi-ABI APK includes expected ABI: $abi" ;;
        *) fail "multi-ABI APK includes unexpected ABI: $abi" ;;
      esac
    done
  fi
  # Every .so must be one of the expected libs (no stray third-party native SDKs).
  # libstream_server.so is the streaming server; libc++_shared.so is the NDK shared STL it links.
  while IFS= read -r so; do
    [ -z "$so" ] && continue
    case "$(basename "$so")" in
      libstream_server.so|libc++_shared.so) ok "native lib: $so" ;;
      *) fail "unexpected native library: $so" ;;
    esac
  done < "$tmp/sos.txt"
  for abi in $abis_in_apk; do
    grep -qx "lib/$abi/libstream_server.so" "$tmp/sos.txt" || fail "lib/$abi/libstream_server.so missing (present libraries: $(grep "^lib/$abi/" "$tmp/sos.txt" | tr '\n' ' '))"
  done
  # Extract libs and check ELF machine + JNI exports when llvm-readelf is available.
  "$UNZIP" -q -o "$apk" 'lib/*/libstream_server.so' -d "$tmp/x" 2>/dev/null || true
  # libc++_shared.so must be packaged exactly for the ABIs whose libstream_server.so links it
  # (after dependency upgrades the armeabi-v7a ELF no longer links it).
  if [ -n "$NDK_READELF" ]; then
    for abi in $abis_in_apk; do
      local f="$tmp/x/lib/$abi/libstream_server.so"
      if [ -f "$f" ] && "$NDK_READELF" -d "$f" 2>/dev/null | grep -Fq "libc++_shared.so"; then
        grep -qx "lib/$abi/libc++_shared.so" "$tmp/sos.txt" || fail "lib/$abi/libc++_shared.so missing (required by libstream_server.so NEEDED)"
      else
        grep -qx "lib/$abi/libc++_shared.so" "$tmp/sos.txt" && fail "lib/$abi/libc++_shared.so packaged but not needed by libstream_server.so"
      fi
    done
  fi
  if [ -n "$NDK_READELF" ]; then
    for abi in $abis_in_apk; do
      local f="$tmp/x/lib/$abi/libstream_server.so"
      [ -f "$f" ] || continue
      local want machine syms
      case "$abi" in
        arm64-v8a) want="AArch64" ;;
        x86_64) want="X86-64" ;;
        armeabi-v7a) want="ARM" ;;
        *) want="?" ;;
      esac
      machine="$("$NDK_READELF" -h "$f" | awk '/Machine:/{print; exit}')"
      case "$machine" in
        *"$want"*) ok "$abi ELF machine: $want" ;;
        *) fail "$abi ELF machine mismatch: $machine" ;;
      esac
      syms="$("$NDK_READELF" --dyn-syms -W "$f" | awk '/Java_com_stremio_mobile_server_JniStreamingServerController_/{n++} END{print n+0}')"
      [ "$syms" -ge 3 ] && ok "$abi JNI exports: $syms" || fail "$abi has only $syms JNI exports (expected 3)"
    done
  else
    echo "  NOTE: llvm-readelf not found (no NDK) — skipping ELF/JNI symbol check"
  fi

  # ---- 4. forbidden SDK / telemetry classes ----
  # Scan classes*.dex for well-known telemetry/ad/updater SDK package prefixes.
  "$UNZIP" -q -o "$apk" 'classes*.dex' -d "$tmp/x"
  # `dexdump -f` prints "Class #N - Class descriptor : 'L...;'" for every class, and reading
  # it in a single process (not awk/sed, which choke on binary-adjacent UTF-8) is deterministic.
  : > "$tmp/classes.txt"
  for dex in "$tmp"/x/classes*.dex; do
    "$DEXDUMP" -f "$dex" 2>/dev/null | LC_ALL=C grep -a "Class descriptor" >> "$tmp/classes.txt" || true
  done
  local dex_class_count; dex_class_count="$(wc -l < "$tmp/classes.txt" | tr -d ' ')"
  echo "  dex class descriptors: $dex_class_count"
  if [ "${dex_class_count:-0}" -lt 10 ]; then
    # Fallback for build-tools without dexdump class listing: descriptor-shaped tokens in strings.
    for dex in "$tmp"/x/classes*.dex; do
      LC_ALL=C strings -n 8 "$dex" | LC_ALL=C grep -aoE 'L[a-zA-Z0-9_/$]+;' >> "$tmp/classes.txt" || true
    done
  fi
  local forbidden='Lcom/google/firebase/|Lcom/posthog/|Lio/sentry/|Lcom/facebook/|Lcom/google/android/gms/ads|Lcom/appsflyer/|Lcom/amplitude/|Lcom/mixpanel/|Lcom/segment/|Lcom/bugsnag/|Lcom/google/android/play/core/review|Lcom/microsoft/appcenter/'
  local hits
  hits="$(LC_ALL=C grep -a -cE "$forbidden" "$tmp/classes.txt" || true)"
  if [ "${hits:-0}" = "0" ]; then
    ok "no telemetry/ad/updater SDK classes found (Firebase, PostHog, Sentry, Facebook, GMS Ads, …)"
  else
    fail "forbidden SDK classes present:"
    LC_ALL=C grep -a -oE "$forbidden[^ ;']*" "$tmp/classes.txt" | sort -u | head -20 >&2 || true
  fi
  # Explicit positive check: our own JNI bridge class survived R8.
  grep -q 'Lcom/stremio/mobile/server/JniStreamingServerController;' "$tmp/classes.txt" \
    && ok "JNI bridge class present in dex" || fail "JNI bridge class missing from dex (R8 stripped it?)"
  grep -q 'Lcom/stremio/mobile/MainActivity\$AndroidWebViewBridge;' "$tmp/classes.txt" \
    && ok "JS bridge class present in dex" || fail "JS bridge class missing from dex (R8 stripped it?)"

  # ---- 5. alignment + signature ----
  "$ZIPALIGN" -c -p 4 "$apk" >/dev/null 2>&1 && ok "zipalign 4-byte page-aligned" || fail "APK is not zipaligned (4-byte page alignment)"
  local sig
  if sig="$("$APKSIGNER" verify --print-certs "$apk" 2>&1)"; then
    ok "signature valid: $(printf '%s\n' "$sig" | grep -m1 'certificate DN' | sed 's/^Signer #1 //')"
  else
    fail "APK signature verification failed: $(printf '%s\n' "$sig" | tail -1)"
  fi

  # ---- 6. optional ADB smoke test ----
  if [ "$ADB" = "1" ]; then
    adb_smoke "$apk" "$pkg"
  fi

  # ---- summary ----
  if [ "$FAIL" = "0" ]; then
    note "RESULT: PASS  $apk"
  else
    note "RESULT: FAIL  $apk"
    return 1
  fi
}

adb_smoke() {
  local apk="$1" pkg="$2"
  note "ADB smoke test on ${ADB_SERIAL:-default device}"
  local -a adb_args=()
  if [ -n "$ADB_SERIAL" ]; then adb_args=(-s "$ADB_SERIAL"); fi
  local adb="${SDK}/platform-tools/adb"
  [ -x "$adb" ] || adb="$(command -v adb || true)"
  [ -n "$adb" ] || { fail "adb not found"; return; }
  local devs
  devs="$("$adb" devices | awk 'NR>1 && $2=="device"' | wc -l | tr -d ' ')"
  if [ "$devs" = "0" ]; then
    echo "  SKIP: no device/emulator connected — ADB smoke test not run"
    return
  fi
  adb_cmd() { "$adb" ${adb_args[@]+"${adb_args[@]}"} "$@"; }
  adb_cmd install -r -t "$apk" >/dev/null || { fail "adb install failed"; return; }
  ok "installed $apk"
  local apk_path
  apk_path="$(adb_cmd shell pm path "$pkg" | tr -d '\r' | head -1 | sed 's/package://')"
  ok "device path: $apk_path"
  local libs
  libs="$(adb_cmd shell run-as "$pkg" ls 2>/dev/null || true)"
  adb_cmd shell am force-stop "$pkg"
  adb_cmd logcat -c
  adb_cmd shell monkey -p "$pkg" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || \
    adb_cmd shell am start -n "$pkg/com.stremio.mobile.MainActivity" >/dev/null
  # Wait for the foreground service to bring up the loopback server. The probe runs from the
  # device itself (toybox nc), so it verifies the on-device 127.0.0.1 binding. A printf with
  # \r\n through `adb shell` quoting is unreliable on toybox sh, so write the request once.
  adb_cmd shell "printf 'GET /settings HTTP/1.0\r\nHost: 127.0.0.1\r\n\r\n' > /data/local/tmp/tuli-probe.txt"
  # Probe strategy:
  #  1) on-device `nc` (toybox) with the request written to /data/local/tmp — works on modern emulators
  #  2) fallback: `adb forward tcp:<host> tcp:11470` + `curl` on the host — needed where the device's
  #     `nc` prints nothing (seen on the API 24 emulator) or is absent.
  local ready=0 probe_out="" probe_via=""
  local host_port=$(( 21470 + (RANDOM % 1000) ))
  for _ in $(seq 1 20); do
    probe_out="$(adb_cmd shell "/system/xbin/nc -w 2 127.0.0.1 11470 < /data/local/tmp/tuli-probe.txt 2>/dev/null" 2>/dev/null | tr -d '\r' || true)"
    if printf '%s' "$probe_out" | grep -q '^HTTP/1\.[01] [1-4][0-9][0-9]'; then ready=1; probe_via="on-device nc"; break; fi
    if command -v curl >/dev/null 2>&1 && adb_cmd forward "tcp:$host_port" tcp:11470 >/dev/null 2>&1; then
      probe_out="$(curl -sS -m 2 -D - -o /dev/null "http://127.0.0.1:$host_port/settings" 2>/dev/null | tr -d '\r' || true)"
      adb_cmd forward --remove "tcp:$host_port" >/dev/null 2>&1 || true
      if printf '%s' "$probe_out" | grep -q '^HTTP/1\.[01] [1-4][0-9][0-9]'; then ready=1; probe_via="adb-forward + host curl"; break; fi
    fi
    sleep 1
  done
  if [ "$ready" = "1" ]; then
    ok "loopback 127.0.0.1:11470 answered ($probe_via): $(printf '%s' "$probe_out" | awk 'NR==1{print; exit}')"
  else
    fail "loopback server did not answer within 20s (last probe: ${probe_out:-<empty>})"
    adb_cmd logcat -d -s TuliServer:* TuliMainActivity:* AndroidRuntime:E | tail -40 >&2 || true
  fi
  local svc
  svc="$(adb_cmd shell dumpsys activity services "$pkg" 2>/dev/null | grep -m1 -E 'StreamingServerService|isForeground' || true)"
  echo "  service state: ${svc:-<none>}"
  adb_cmd logcat -d -s TuliServer:* TuliMainActivity:* | tail -15 || true
  # Stop: force-stop the app, then confirm the port is closed (process death stops the server).
  adb_cmd shell am force-stop "$pkg"
  sleep 2
  local after_out=""
  if command -v curl >/dev/null 2>&1 && adb_cmd forward "tcp:$host_port" tcp:11470 >/dev/null 2>&1; then
    after_out="$(curl -sS -m 2 -D - -o /dev/null "http://127.0.0.1:$host_port/settings" 2>/dev/null | tr -d '\r' || true)"
    adb_cmd forward --remove "tcp:$host_port" >/dev/null 2>&1 || true
  fi
  if [ -z "$after_out" ]; then
    after_out="$(adb_cmd shell "/system/xbin/nc -w 2 127.0.0.1 11470 < /data/local/tmp/tuli-probe.txt 2>/dev/null" 2>/dev/null | tr -d '\r' || true)"
  fi
  if printf '%s' "$after_out" | grep -q '^HTTP/1\.[01] [1-4][0-9][0-9]'; then
    fail "127.0.0.1:11470 still answering after force-stop"
  else
    ok "server stopped after force-stop (port 11470 refused)"
  fi
  adb_cmd shell "rm -f /data/local/tmp/tuli-probe.txt"
}

if [ -n "$APK_DIR" ]; then
  [ -d "$APK_DIR" ] || die "--all directory not found: $APK_DIR"
  shopt -s nullglob
  apks=("$APK_DIR"/*.apk)
  [ ${#apks[@]} -gt 0 ] || die "no APKs in $APK_DIR"
  rc=0
  for a in "${apks[@]}"; do
    if ! ( check_apk "$a" ); then rc=1; fi
  done
  exit $rc
fi
[ -n "$APK" ] || die "no APK given (try --help)"
check_apk "$APK"
