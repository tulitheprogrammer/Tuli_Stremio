# Phase 0 — Reference Audit

Date: 2026-12-26
Reference checkout (read-only, untracked): `refs/stremio-android` @ `4bdef3b6be1186d9aa22acd8b3ec391c22f0e083` (v1.2.4, 2026-07-02), cloned from `stremio-native/stremio-android`.

The reference repo is **not** a submodule and is not shipped. Its `.gitmodules` actually points to
`perpetus/stremio-core-kotlin` and `perpetus/stream-server` (forks), while the org-level
`stremio-native/stream-server` is what we vendor.

## 1. Reusable patterns extracted from the reference

### a) `cargo-ndk` flags (from `app/build.gradle.kts` `buildStreamServer*` tasks and
`.github/workflows/release-apk.yml`)

Reference command:

```text
cargo ndk --target aarch64-linux-android --platform 24 build --release \
  --features libtorrent --no-default-features
```

- They build with the `libtorrent` feature (C++ libtorrent + OpenSSL via vcpkg, **requires vcpkg
  and Android NDK**), not `librqbit`.
- Their CI uses `ndk-version: r27c` while README/build.gradle ask for NDK `29.0.13846066`;
  `release-apk.yml` pins `nttld/setup-ndk@v1` r27c. This is an inconsistency in the reference.
- Targets: `armeabi-v7a -> armv7-linux-androideabi`, `arm64-v8a -> aarch64-linux-android`,
  `x86 -> i686-linux-android`, `x86_64 -> x86_64-linux-android`; `--platform 24` aligns with
  `minSdk 24`.
- Output is `libstream_server.so` from the `cdylib` (`server/Cargo.toml` `[lib] name = "stream_server"`).
  It is packaged into `jniLibs/<abi>/libstream_server.so` and loaded with
  `System.loadLibrary("stream_server")` (NOT extracted as an executable!).
- vcpkg triplets used by the reference are hand-written (`VCPKG_CMAKE_SYSTEM_NAME Android`,
  `VCPKG_CMAKE_SYSTEM_VERSION 24`, static libs); OpenSSL comes from vcpkg (`OPENSSL_DIR`,
  `PKG_CONFIG_PATH`, `PKG_CONFIG_SYSROOT_DIR`).
- Our default Android path avoids the whole vcpkg/libtorrent toolchain: build with
  `--no-default-features --features librqbit --platform 24` (pure Rust, no NDK C++ needed),
  per Phase 2 findings.

### b) Foreground Service lifecycle (`app/src/main/java/com/stremio/mobile/server/ServerService.kt`,
`ServerUtils.kt`)

- `ServerService : Service` with `onBind -> null`, a low-importance notification channel, and
  `ServiceCompat.startForeground(this, NOTIFICATION_ID=11470, notification, FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)`.
- The service is only a **notification holder**; the native server is started separately from the
  controller via `startForegroundService(Intent)` -> service returns `START_STICKY`.
- Manifest: `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, `POST_NOTIFICATIONS`,
  `INTERNET`, `ACCESS_NETWORK_STATE`, `RECEIVE_BOOT_COMPLETED`, `REQUEST_INSTALL_PACKAGES`.
- It has no stop action handling (`onDestroy` just stops foreground); our implementation
  improves this with a `START/STOP` action contract, crash backoff, log ring buffer, and graceful
  stop via signal.

### c) Player wiring (Media3/ExoPlayer vs MPV)

- Reference has a backend-neutral `Player` interface (`Player.kt`) with `ExoStreamPlayer`
  (Media3 `media3-exoplayer:1.10.1`, `media3-ui:1.10.1`) as default and `MpvStreamPlayer` (vendored
  `third_party/mpv-android-lib`, 4 ABIs, prebuilt `.so`) as optional; unknown engine falls back
  to ExoPlayer.
- `Player` exposes `createView`, `load(uri, startPositionMs, subtitles, ...)`, `selectAudioTrack`,
  `selectSubtitleTrack`, track lists from `runtimeState`, no-op/unsupported on the other backend.
- Our wrapper keeps ExoPlayer only (no MPV .so = smaller APK, no GPL mpv obligation); the
  `NativePlayer` interface is kept backend-neutral so libVLC can be added later.

### d) Split-APK GitHub Actions workflow (`release-apk.yml`)

- Matrix job per ABI builds `libstream_server.so` and uploads `jniLibs/<abi>`; release job
  downloads all artifacts into `app/src/main/jniLibs/`, then runs `./gradlew :app:assembleRelease`
  with ABI splits (`splits { abi { isEnable = true; reset(); include(...); isUniversalApk = true } }`),
  copies APKs via `collect-apks.py`, verifies expected filenames, uploads artifacts and publishes
  a GitHub Release.
- Also needs `:mpv-android-lib:assembleRelease` (their vendored MPV module).

### e) Telemetry found in the reference (to avoid)

- `com.google.firebase:firebase-analytics`, `firebase-crashlytics`, `firebase-perf`, plugin
  `google-services`, `com.posthog:posthog-android:3.51.0` and `POSTHOG_API_KEY` buildConfigField.
- Facebook SDK (`facebook-login`) and `REQUEST_INSTALL_PACKAGES` self-updater (`update/` package).
- Our wrapper includes **none** of these. It also disables the Service Worker in `stremio-web`
  (`SERVICE_WORKER_DISABLED=true`) and builds `stremio-web` with `SENTRY_DSN` unset (null).

## 2. Architecture decision

**We stay on `WebViewAssetLoader` + bundled `upstream/stremio-web` assets.** Reasons:

1. `stremio-web` (GPL-2.0) is the reference UI and is already configured to talk to a streaming
   server at `http://127.0.0.1:11470/` (`DEFAULT_STREAMING_SERVER_URL` in
   `src/common/CONSTANTS.js`) with settings `streamingServerUrl` selectable from the UI.
2. `stremio-core` ships `stremio-core-web` (WASM) as its only maintained bridge; the Kotlin
   bridge (`stremio-core-kotlin`) is archived. The reference's `streamio-core-kotlin` submodule is
   the `perpetus/stremio-core-kotlin` fork, another thing we do not want to depend on.
3. Native Compose rewrite (the reference's route) would mean depending on the archived Kotlin
   core bridge; not acceptable.

The UI origin is served at `https://appassets.androidplatform.net/` via `WebViewAssetLoader`;
loopback `http://127.0.0.1:11470` is allowed by WebView's mixed-content behavior for
`localhost`/`127.0.0.1` (verified by documentation; cannot be verified on hardware here because
no device/emulator is attached).

## 3. Phase 0 exit gate

| Gate | Result |
|---|---|
| Submodules `stremio-core` (MIT), `stremio-web` (GPL-2.0), `stream-server` (MIT) cloned and pinned | done (`docs/upstream-patches.md`) |
| `stremio-core-kotlin` archived, not a dependency | confirmed via GitHub API (`archived: true`) |
| JNI entry points confirmed at `stream-server@v0.1.8` `server/src/jni.rs` | yes, 3 functions |
| License compatibility documented | yes, see table above |
| UI path confirmed | `WebViewAssetLoader` + bundled `stremio-web` |

## 4. Mismatches found (reported, not silently worked around)

1. **`stream-server@v0.1.8` cannot cross-compile for Android without an OpenSSL for Android
   aarch64/x86_64, even with `--features librqbit --no-default-features`.** `cargo tree
   --target aarch64-linux-android --no-default-features --features librqbit -p server` still
   pulls `openssl-sys -> native-tls <- librqbit -> reqwest 0.12` and `server -> reqwest 0.13
   (default native-tls)` + direct `native-tls`/`tokio-native-tls`. The reference solves it by
   cross-building OpenSSL + libtorrent with vcpkg. We instead add one isolated patch
   (`patches/stream-server/0001-...`) that switches `reqwest` to `rustls-tls`, and vendors
   OpenSSL only for `native-tls` on Android; see Phase 2.
2. **Reference CI NDK version (r27c) != README/Gradle NDK (29.0.13846066).** We pin NDK
   `29.0.13846066` in `android/gradle.properties`/CI.
3. **`stremio-web@v6.3.2` wants `@stremio/stremio-core-web@0.71.2`, but we pin core at 0.72.0.**
   Documented above; handled in `scripts/build-web-assets.sh`.
4. **`stremio-web` UI is a desktop web app** with some desktop-only shell hooks
   (`window.chrome?.webview`, `PlatformProvider` shell). No `shell` global is required for
   playback; server URL defaults to `http://127.0.0.1:11470/`.
5. **`stremio-web` v6.3.2 has `webpack.config.js` with a `COMMIT_HASH` path segment**; assets are
   emitted under `build/<commit>/...`. Our AssetLoader serves the whole `assets/web` tree, so no
   rewrite is needed. `workbox` service worker is disabled by `SERVICE_WORKER_DISABLED=true`.
6. **`@stremio/stremio-video` requires `WebCodecs`?** Not checked; if plain `<video>` is used it
   works. If the bundled video needs MSE/EME, the WebView uses the stock Chromium media stack;
   native ExoPlayer is wired for direct/range/HLS streams from `stream-server` only when the web
   player hands off a URL via the `NativePlayer` JS bridge (documented in Phase 4 README).
