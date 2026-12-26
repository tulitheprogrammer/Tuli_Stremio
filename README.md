# Tuli Stremio — standalone open-source Android Stremio APK

A self-contained Android build that replaces Stremio's proprietary `server.js` with the
open-source Rust [`stremio-native/stream-server`](https://github.com/stremio-native/stream-server)
(embedded via JNI), renders the upstream [`Stremio/stremio-web`](https://github.com/Stremio/stremio-web)
UI inside a hardened loopback-served WebView, and plays loopback streams with a native
Media3/ExoPlayer player. Upstream `Stremio/stremio-core` is the WASM core bridge. Telemetry,
analytics SDKs and self-updaters are absent by construction.

## Repository layout

```
upstream/stremio-core        git submodule, pinned tag stremio-core-web-v0.72.0 (MIT)
upstream/stremio-web         git submodule, pinned tag v6.3.2 (GPL-2.0)
vendor/stream-server         git submodule, pinned tag v0.1.8 (MIT)
patches/stream-server/       isolated Android patch series applied during builds only
wrapper/web-inject/          runtime config.js + native bridge.js injected into staged web assets
android/                     Gradle project: app module (Kotlin, Media3, WebView host)
  app/src/main/java/com/stremio/mobile/
    MainActivity.kt          WebView host, OriginPolicy.enforcing WebViewClient, JS bridge
    webview/OriginPolicy.kt  pure URL admission policy (unit tested)
    server/                  StreamingServerService (foreground), ServerSupervisor, JNI, LogRing
    player/                  NativePlayer interface, ExoNativePlayer (Media3), NativePlayerActivity
scripts/                     sync-upstream / build-server-android / build-web-assets / verify-apk / verify-server-smoke
docs/                        security-audit, emulators, verification, build-environment, patches, phase-0-audit
pins.env                     pinned upstream SHAs and SDK levels
refs/                        untracked read-only reference checkout (Phase 0 audit)
```

## Quick start (reproducible build)

Toolchain (see `docs/build-environment.md` for versions and install lines):

- JDK 21, Android SDK platform 37 + build-tools 37.0.0, NDK 29.0.13846066
- Rust stable with `aarch64-linux-android`, `x86_64-linux-android`, `armv7-linux-androideabi`,
  `wasm32-unknown-unknown` targets, `cargo-ndk`, `wasm-pack`
- Node >= 22, pnpm 11.8.0, GNU sed on macOS (`brew install gnu-sed`)

```bash
# 0. fetch pinned submodules
git submodule update --init --depth 1

# 1. verify pins + patch series (read-only, patches replayed on a throwaway export)
scripts/sync-upstream.sh --check-patches

# 2. cross-compile libstream_server.so for arm64-v8a + x86_64 (+ armeabi-v7a)
export ANDROID_NDK_HOME=~/.local/share/tuli-android-sdk/ndk/29.0.13846066
scripts/build-server-android.sh --abi arm64-v8a --abi x86_64 --abi armeabi-v7a

# 3. build core-web WASM, stremio-web bundle, stage into android assets
scripts/build-web-assets.sh

# 4. Android build + tests
cd android
export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
export ANDROID_HOME=~/.local/share/tuli-android-sdk
./gradlew --no-daemon :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease
# (optional, needs a device/emulator) ./gradlew :app:connectedDebugAndroidTest

# 5. audit APK(s); add --adb for on-device install/probe/stop smoke test
scripts/verify-apk.sh android/app/build/outputs/apk/debug/app-arm64-v8a-debug.apk --allow-debug-id
scripts/verify-apk.sh --all android/app/build/outputs/apk/release
```

See `docs/verification.md` for the recorded outputs of every gate, and `docs/phase-0-audit.md`
for the reference audit.

## Architecture at a glance

- `MainActivity` serves `assets/web` from `LocalAssetServer` — a loopback-only static server
  on `http://127.0.0.1:11471/<random-token>/` (the stremio-core Worker's `fetch()` bypasses
  `WebViewAssetLoader`, so the asset loader cannot serve the WASM binary; see
  `docs/verification.md`). `WebViewClient` polices subresources and external navigation via
  `OriginPolicy` (loopback streaming server + https allowed; other http and non-web schemes
  blocked; external links go to the system browser). `window.TuliNative` (JSON-only bridge) is
  injected for playback hand-off.
- `StreamingServerService` is a `mediaPlayback` foreground service that drives `ServerSupervisor`:
  JNI `startServerNative(context, configDir, cacheDir, 11470)` → loopback readiness probe
  (`GET /settings`) → Ready; periodic health check; crash backoff (1s → 30s, max 5 failures /
  5 min); log-file tailing into a bounded in-memory `LogRing`; graceful `stopServerNative()` on
  stop/destroy.
- `TuliBridge` (`wrapper/web-inject/bridge.js`) exposes `playNative`/`serverStatus` and can hand
  loopback (non-HLS) stream URLs to `NativePlayerActivity` (Media3/ExoPlayer, HTTP range + HLS +
  VTT/SRT subtitles). Only loopback URLs are accepted by `TuliNative.play`.
- Native playback is behind `NativePlayer` so libVLC/MPV can be swapped in without touching the
  WebView host.

## Security audit

External modules are audited with `osv-scanner` (OSV/RUSTSEC/GHSA) on the *shipped* dependency
graphs (Rust crates compiled into `libstream_server.so`, wasm32 crates in the core WASM, npm
production closure, Gradle runtime classpath). Reachable advisories with a fixed release were
remediated via isolated patches (`patches/stream-server/0007-*`, `patches/stremio-core/0001-*`,
`patches/stremio-web/0001-*`, Gradle guava force). See `docs/security-audit.md` for inventory,
before/after numbers, and accepted-risk reasoning for the remaining items. Re-audit steps are
in §6 of that file; raw scan data in `docs/security-evidence/`.

## Known limitations (as built)

- On-device verification ran on emulators, not a physical device: API 35 arm64 (`tuli_test`) and
  API 24 arm64 (`tuli_test_api24`) both pass `verify-apk.sh --adb` and the 5 instrumented tests
  (`docs/emulators.md`). The x86_64 emulator cannot boot on an Apple Silicon host (QEMU2 cross-arch
  unsupported); the x86_64 split is verified statically only. On the API 24 image the system
  WebView is Chromium 52 and cannot parse the modern JS bundle, so the native server/FGS are
  verified there but the web UI is not (real API 24 devices with an up-to-date WebView are needed
  to exercise the UI).
- The `libtorrent` backend is **not** built by default (needs vcpkg + Android libtorrent +
  OpenSSL; `BACKEND=libtorrent` is supported by the script when those are provided).
- HLS streams are left to the web player by default (`TULI.nativeHls` gate) so upstream
  stremio-video subtitle/burn-in behavior is unchanged; HTTP-range streams can be played natively.
- FFmpeg/ffprobe are not bundled; transcoding/HLS features of stream-server that need FFmpeg
  binaries on PATH are unavailable on-device.
- Upstream `stremio-web@v6.3.2` pins `@stremio/stremio-core-web@0.71.2` while this repo pins core
  `0.72.0`; `scripts/build-web-assets.sh` overlays the locally built 0.72.0 bridge into
  `node_modules` (documented in `docs/upstream-patches.md`). Switch `pins.env` to
  `stremio-core-web-v0.71.2` if a UI regression appears.
- `stremio-web` `index.html` references two external scripts (Chromecast sender, Apple Sign-in).
  They are kept in the upstream HTML but cannot load because `OriginPolicy` blocks non-https /
  non-allowlisted script origins… (the https Apple script is reachable only if the WebView loads
  it; the app does not use Apple Sign-in).
- The `stremio-web` GPL-2.0 license means the combined APK distribution is GPL-2.0. See
  `docs/upstream-patches.md`.
