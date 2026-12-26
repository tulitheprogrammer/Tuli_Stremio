# Test Devices / Emulators

Android SDK used: `$HOME/.local/share/tuli-android-sdk` (`ANDROID_HOME`). Host: macOS 26,
Apple Silicon (arm64). Android Emulator 37.3.10.0.

## Installed SDK packages

```
platform-tools
platforms;android-37.0
build-tools;37.0.0
ndk;29.0.13846066
emulator
system-images;android-35;default;arm64-v8a
system-images;android-35;default;x86_64
system-images;android-24;default;arm64-v8a
```

## AVDs

| AVD | Image | API | ABI | Boots on this host? |
|---|---|---|---|---|
| `tuli_test` | `system-images;android-35;default;arm64-v8a` | 35 | arm64-v8a | ✅ yes (~25 s) |
| `tuli_test_api24` | `system-images;android-24;default;arm64-v8a` | 24 (minSdk floor) | arm64-v8a | ✅ yes |
| `tuli_test_x86_64` | `system-images;android-35;default;x86_64` | 35 | x86_64 | ❌ not bootable on Apple Silicon |

### x86_64 emulator: not supported on Apple Silicon

```
$ emulator -avd tuli_test_x86_64 -no-window ...
FATAL | Avd's CPU Architecture 'x86_64' is not supported by the QEMU2 emulator on aarch64 host.
        System image must match the host architecture.
```

The x86_64 system image is installed and the AVD exists, but the Android Emulator cannot run
it on an aarch64 host (no cross-arch QEMU2). The x86_64 split is therefore verified statically
by `scripts/verify-apk.sh` (ELF machine, JNI exports, NEEDED libs, ABI list) — which is the
same level of check the arm64 split gets — but not by on-device execution. A real x86_64 device
is needed for an on-device x86_64 smoke test.

## Boot commands

```bash
export ANDROID_HOME=$HOME/.local/share/tuli-android-sdk
export ANDROID_SDK_ROOT=$ANDROID_HOME
export PATH="$ANDROID_HOME/emulator:$ANDROID_HOME/platform-tools:$PATH"

# API 35 arm64 (primary)
emulator -avd tuli_test -no-window -no-audio -no-boot-anim -no-snapshot \
  -gpu swiftshader_indirect -memory 3072 &

# API 24 arm64 (minSdk floor)
emulator -avd tuli_test_api24 -no-window -no-audio -no-boot-anim -no-snapshot \
  -gpu swiftshader_indirect -memory 2048 &

adb wait-for-device
until [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = "1" ]; do sleep 2; done
adb shell getprop ro.build.version.sdk      # 35 / 24
adb shell getprop ro.product.cpu.abi        # arm64-v8a
```

Stop with `adb emu kill`.

## Verification results

### API 35 arm64 (`tuli_test`)

```
$ scripts/verify-apk.sh android/app/build/outputs/apk/debug/app-arm64-v8a-debug.apk --allow-debug-id --adb
  == Auditing app-arm64-v8a-debug.apk (39M)
  ok:   web asset present: assets/web/index.html
  ok:   web asset present: assets/web/tuli/config.js
  ok:   web asset present: assets/web/tuli/bridge.js
  ok:   web asset present: assets/web/manifest.sha256
  ok:   core WASM bridge present in assets (1 .wasm)
  ok:   arm64-v8a JNI exports: 3
  ok:   no telemetry/ad/updater SDK classes found
  ok:   zipalign 4-byte page-aligned
  ok:   signature valid
  ok:   loopback 127.0.0.1:11470 answered (adb-forward + host curl): HTTP/1.1 200 OK
  ok:   server stopped after force-stop (port 11470 refused)
  == RESULT: PASS

$ bash scripts/verify-server-smoke.sh --adb --abi arm64-v8a
  runner: com.stremio.mobile.debug.test/androidx.test.runner.AndroidJUnitRunner
  Time: 0.104
  OK (5 tests)
```

All 5 `StreamingServerInstrumentedTest` tests run (none skipped):
`nativeLibraryIsPackagedForThisAbi`, `fingerprintFileIsWrittenOnce`,
`readinessProbeIsFalseWhenServerStopped`, `jniServerStartsBindsLoopbackAndStops`,
`foregroundServiceTransitionsToReady`.

### API 24 arm64 (`tuli_test_api24`) — minSdk floor

```
$ scripts/verify-apk.sh android/app/build/outputs/apk/debug/app-arm64-v8a-debug.apk --allow-debug-id --adb
  == Auditing app-arm64-v8a-debug.apk (40M)
  ok:   package=com.stremio.mobile.debug versionName=0.1.0 versionCode=1 minSdk=24 targetSdk=37
  ok:   ... (static checks identical to API 35)
  ok:   loopback 127.0.0.1:11470 answered (adb-forward + host curl): HTTP/1.1 200 OK
  ok:   service state: ServiceRecord{... StreamingServerService} isForeground=true foregroundId=11470
  ok:   server stopped after force-stop (port 11470 refused)
  == RESULT: PASS

$ bash scripts/verify-server-smoke.sh --adb --abi arm64-v8a
  runner: com.stremio.mobile.debug.test/androidx.test.runner.AndroidJUnitRunner
  Time: 0.441
  OK (5 tests)
```

Findings on API 24 (Android 7.0):
- The native server, JNI bridge, foreground service, readiness probe and all 5 instrumented
  tests work on API 24.
- Two API-24-only caveats, both outside the native server:
  1. The system WebView on the API 24 image is Chromium 52, which cannot parse the modern
     JS bundle produced for stremio-web (console: `SyntaxError: Unexpected token ...` in
     `scripts/main.js`). The app shell loads and the FGS/server start, but the web UI does not
     render under WebView 52. Real API 24 devices ship a much newer Chrome/WebView when
     up-to-date; testing the UI on API 24 needs a WebView provider from Play Store (not
     present on `default` AOSP images).
  2. `/system/xbin/nc` on the API 24 image is a BusyBox build that reads the request but
     prints nothing to stdout, so the on-device `nc` probe can't see the HTTP response.
     `verify-apk.sh` now falls back to `adb forward tcp:<port> tcp:11470` + host `curl`,
     which returns `HTTP/1.1 200 OK` and confirms the server is answering on the device.
  3. `pm grant android.permission.POST_NOTIFICATIONS` is not needed on API 24 (permission
     doesn't exist); on API 35 release builds a notification permission dialog appears on
     first launch and was dismissed in tests via `pm grant` + BACK.

## Scripts changed for multi-device operation

- `scripts/verify-apk.sh`: probe falls back to `adb forward` + host `curl` when the device
  `nc` prints nothing; post-force-stop check uses the same fallback; libc++_shared presence
  is checked per-ABI against the ELF's NEEDED list; web-asset presence checks added.
- `scripts/verify-server-smoke.sh`: installs the `androidTest` APK if present and discovers
  the instrumentation runner from `pm list instrumentation` (the runner is registered under
  `com.stremio.mobile.debug.test`, not the app package).
- `scripts/build-server-android.sh`: stages `libc++_shared.so` only when the built
  `libstream_server.so` actually has it in NEEDED (after the 0007 dependency upgrades the
  armeabi-v7a ELF no longer links it).

## Reproduce all gates

```bash
export ANDROID_HOME=$HOME/.local/share/tuli-android-sdk
export PATH="$ANDROID_HOME/platform-tools:$PATH"

# static audit of every release split (no device needed)
scripts/verify-apk.sh --all android/app/build/outputs/apk/release

# per-emulator: boot AVD, then
scripts/verify-apk.sh android/app/build/outputs/apk/debug/app-arm64-v8a-debug.apk --allow-debug-id --adb
bash scripts/verify-server-smoke.sh --adb --abi arm64-v8a
cd android && ./gradlew --no-daemon :app:connectedDebugAndroidTest
```
