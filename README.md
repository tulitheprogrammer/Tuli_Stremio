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
scripts/                     sync-upstream / build-server-android / build-web-assets / verify-apk
docs/                        audit + build environment + patches + release notes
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

## Known limitations (as built)

- **No device/emulator attached during this build**, so instrumented tests
  (`connectedDebugAndroidTest`) and `verify-apk.sh --adb` are written but not executed here. The
  JNI library is verified statically (ELF machine, 3 JNI exports, stripped) and the native server
  code is the upstream v0.1.8 librqbit build with the minimal patch series in
  `patches/stream-server/`.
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
