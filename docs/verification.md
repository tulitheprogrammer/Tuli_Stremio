# Verification Record (Phases 0–5)

Date: 2026-12-26. Host: macOS 26, arm64 (Apple M4). Devices used for on-device checks:
Android 15 (API 35) `default;arm64-v8a` emulator (`tuli_test`, WebView 124.0.6367.219) and
Android 7.0 (API 24) `default;arm64-v8a` emulator (`tuli_test_api24`, minSdk floor).
See `docs/emulators.md` for the emulator matrix (the x86_64 image cannot boot on an Apple
Silicon host) and `docs/security-audit.md` for the external-module audit.

## Post-audit re-verification (dependency upgrades, patch 0007)

After the security audit upgraded the Rust/npm/Gradle dependencies (`patches/stream-server/0007-*`,
`patches/stremio-core/0001-*`, `patches/stremio-web/0001-*`, Gradle guava force):

- `scripts/build-server-android.sh --abi arm64-v8a --abi x86_64 --abi armeabi-v7a` → clean
  build, all 3 ABIs OK (after the cxx bump the C++ bridge symbol prefix must match: `cxx`,
  `cxx-build`, `cxx-gen` all at 1.0.206/0.7.206; stale target artifacts caused a `dlopen`
  failure `cxxbridge1$206$FreeString` which a clean rebuild fixed).
- `:app:testDebugUnitTest` (14), `:app:assembleDebug`, `:app:assembleDebugAndroidTest`,
  `:app:assembleRelease` (R8) → BUILD SUCCESSFUL.
- `scripts/verify-apk.sh --all android/app/build/outputs/apk/release` → all 4 splits PASS.
- API 35 arm64: `verify-apk.sh ... --adb` → PASS, `verify-server-smoke.sh --adb` → `OK (5 tests)`,
  release APK installs and boots the upstream Stremio UI (screenshot check).
- API 24 arm64: `verify-apk.sh ... --adb` → PASS (probe via `adb forward` + host curl:
  `HTTP/1.1 200 OK`), `verify-server-smoke.sh --adb` → `OK (5 tests)`.
- `scripts/sync-upstream.sh --check-patches` → all 9 patches apply cleanly to the pinned trees.

## Phase 0 — Reference audit

- `refs/stremio-android` cloned at `4bdef3b6` (v1.2.4) read-only, untracked.
- Findings + license table + architecture decision: `docs/phase-0-audit.md`,
  `docs/upstream-patches.md`.
- Confirmed `Stremio/stremio-core-kotlin` archived (GitHub API `archived: true`).
- UI path: loopback static server + bundled `stremio-web` (originally planned
  `WebViewAssetLoader`; see Phase 4 "Asset transport" for why it changed).

## Phase 1 — Bootstrap & alignment guardrails

```
$ bash scripts/sync-upstream.sh verify
  OK upstream/stremio-core @ stremio-core-web-v0.72.0 (e0b1862fd4b5a1f5714dba4d824ead0f580e9372)
  OK upstream/stremio-web @ v6.3.2 (5306f4e313507787e76a7ae1060d321716996341)
  OK vendor/stream-server @ v0.1.8 (4f29c489ee38820f80166267ebc71538bf50e63d)

$ bash scripts/sync-upstream.sh --check-patches
  OK 0001-android-vendored-openssl ... through ... OK 0006-android-rustls-platform-verifier-init
  All patches apply cleanly.
```

Patch series (all in `patches/stream-server/`, applied only during build, reverted on exit):

| Patch | Why |
|---|---|
| 0001 | Android-only vendored OpenSSL for `native-tls` (openssl-sys is in the graph even with librqbit) |
| 0002 | `enginefs` default-features off in `server/Cargo.toml` (server selects backend features explicitly) |
| 0003 | `enginefs/src/lib.rs` librqbit `new()` referenced `EngineCacheConfig` without import |
| 0004 | librqbit compat impls: `new_disk_backed`, `new_with_storage`, `update_speed_profile`, `update_torrent_settings`, `set_seeding_enabled`, `seeding_enabled`, `focus_torrent`, `resume_all_torrents`, `pause_all_torrents`, `set_streaming_mode` (upstream only implemented these for libtorrent; `server` calls them unconditionally) |
| 0005 | librqbit persistent DHT path: `dirs::config_dir()` is None on Android → `Session::new` fails "error initializing persistent DHT"; pin `download_dir/dht.json` |
| 0006 | `rustls-platform-verifier` init: add Android `Context` as first JNI arg to `startServerNative` and call `init_with_env`; without it the process aborts ("Expect rustls-platform-verifier to be initialized") on first TLS use |

## Phase 2 — Native cross-compilation

```
$ ANDROID_NDK_HOME=.../ndk/29.0.13846066 scripts/build-server-android.sh \
    --abi arm64-v8a --abi x86_64 --abi armeabi-v7a
  OK arm64-v8a:   ELF=AArch64 jni_symbols=3 symtab_present=0 libc++_shared=staged size=21766856
  OK x86_64:      ELF=X86-64  jni_symbols=3 symtab_present=0 libc++_shared=staged size=25772848
  OK armeabi-v7a: ELF=ARM     jni_symbols=3 symtab_present=0 libc++_shared=staged size=13949020
```

Backend: `--no-default-features --features librqbit` (pure Rust). `libtorrent` needs
vcpkg-built libtorrent + OpenSSL for Android and is opt-in (`BACKEND=libtorrent`).

`libstream_server.so` NEEDED: `libc++_shared.so libdl.so libm.so libc.so` (C++ from the
vendored OpenSSL build; the NDK's `libc++_shared.so` is staged next to it per ABI). No
libtorrent/OpenSSL shared libs.

Smoke test (host-side): `scripts/verify-server-smoke.sh --abi <abi>` → OK for all three ABIs.

On-device smoke (emulator, arm64): `StreamingServerInstrumentedTest`
- `nativeLibraryIsPackagedForThisAbi`: PASS
- `fingerprintFileIsWrittenOnce`: PASS
- `readinessProbeIsFalseWhenServerStopped`: PASS
- `jniServerStartsBindsLoopbackAndStops`: PASS (start → `GET /settings` 2xx/3xx/4xx → stop → port closed)
- `foregroundServiceTransitionsToReady`: PASS (service start → Ready on 127.0.0.1:11470 → stop → Stopped)

## Phase 3 — Bundled stremio-web assets

Built from pinned sources:
- `stremio-core-web` v0.72.0: wasm-pack modern + legacy, bridge.js, worker.js (GNU sed needed on macOS).
- Overlay onto `stremio-web` node_modules (`0.71.2` declared upstream → `0.72.0` shipped).
- `SERVICE_WORKER_DISABLED=true SENTRY_DSN= pnpm exec webpack --mode production`.
- Staged to `android/app/src/main/assets/web/` (112 files, 28.3 MiB, manifest.sha256).
- Injected `tuli/config.js` + `tuli/bridge.js`; removed `*.map`, `service-worker.js`,
  `workbox-*.js`, and `.well-known/` (aapt2 silently drops `_`/`.`-prefixed asset paths).
- Gradle `verifyWebAssets` task checks manifest + presence + no `_`/`.` components.

Observed in the packaging step: aapt2 drops asset paths whose components start with `_` or `.`,
which silently removed the original `_tuli/` injection directory from the APK. Renamed to
`tuli/` and guarded in `verifyWebAssets` and `verify-apk.sh`.

## Phase 4 — Android service, WebView host, native player

Build:
- `./gradlew :app:testDebugUnitTest` — 14 unit tests, 0 failures (OriginPolicy, LogRing,
  WebAssetPathHandler sanitize/MIME, PlaybackRequest).
- `./gradlew :app:connectedDebugAndroidTest` — 5/5 pass on API 35 arm64 emulator.
- `./gradlew :app:assembleDebug :app:assembleRelease` — OK, including R8/lintVital.

### Asset transport (deviation from the original plan, with evidence)

Originally `MainActivity` served `assets/web` at `https://appassets.androidplatform.net/` with
`WebViewAssetLoader`. On-device the page loaded but the core reported
`Failed to initialize core: TypeError: Failed to fetch`. Instrumentation showed:
- the main thread fetched the WASM asset fine (`status=200`), but
- the stremio-core Worker's `fetch()` of the same-origin WASM **never reached**
  `WebViewClient.shouldInterceptRequest` (verified with a minimal same-origin Worker test), and
  threw `TypeError: Failed to fetch`.
- Also, upstream webpack `publicPath` is `/`, so the worker requests
  `/<commit>/binaries/stremio_core_web_bg.wasm` (root-relative), not `/assets/web/...`.

Fix: `LocalAssetServer` — an in-process `ServerSocket` bound to `127.0.0.1` only, serving
`assets/web` with the same sanitization as `WebAssetPathHandler` (no `..`, no traversal),
under a random 128-bit path token `/<token>/...` (persisted in private SharedPreferences) so other apps cannot guess it.
Stable port 11471 (falls back to ephemeral if taken) keeps the origin — and therefore the
WebView's localStorage profile — stable. `WebViewAssetLoader` is no longer used.
After the change, on the emulator: core initializes, catalogs load from Stremio API, posters
load, the upstream UI renders (screenshot check: home + promotional dialog), no console errors.

Playback hand-off: `TuliNative.play(json)` only accepts loopback 127.0.0.1:11470 URLs
(`OriginPolicy.isAllowedNativePlaybackUrl`) and launches `NativePlayerActivity`
(Media3/ExoPlayer 1.10.1, HTTP range + HLS + VTT/SRT subtitle tracks, DPAD controls).

Background/screen-off soak: app backgrounded + screen off 45 s → process alive, FGS still
`isForeground=true types=0x00000002` (mediaPlayback), 127.0.0.1:11470 still accepting.

## Phase 5 — Hardening, telemetry-free packaging, APK verification

`scripts/verify-apk.sh` checks: aapt2 badging (package id, version, minSdk 24, targetSdk 37,
label, launchable activity), permission allowlist (7 permissions), web assets actually present
in the APK, native libs per ABI (ELF machine, 3 JNI exports, NEEDED libs), dex class scan for
forbidden SDKs (Firebase, PostHog, Sentry, Facebook, GMS Ads, AppsFlyer, …), zipalign, apksigner.

Results (release build signed with a local test keystore, see `docs/build-environment.md`):

| APK | Size | Result |
|---|---|---|
| `app-arm64-v8a-release.apk` | 22 MB | PASS |
| `app-armeabi-v7a-release.apk` | 20 MB | PASS |
| `app-x86_64-release.apk` | 22 MB | PASS |
| `app-universal-release.apk` | 39 MB | PASS |
| `app-arm64-v8a-debug.apk --allow-debug-id --adb` | 40 MB | PASS, incl. install → probe `HTTP/1.0 200 OK` → force-stop → port refused |

Release APK installed on the API 35 emulator: UI boots, FGS foreground, server responds;
screenshot shows the upstream Stremio home screen.

## Known limitations

- No physical device; all on-device checks ran on an arm64 API 35 emulator with software GPU.
  Native playback was compiled and its hand-off path unit-checked, but a real stream/torrent
  playback session was not exercised end-to-end (no catalog/addon playback driven in the test).
- `libtorrent` backend not built (needs vcpkg cross build); `librqbit` is used.
- FFmpeg/ffprobe are not bundled → stream-server transcoding/HLS features needing them are
  unavailable on-device.
- HLS streams are not auto-handed to the native player (gate `__TULI__.nativeHls`); HTTP-range
  loopback streams can be played natively.
- Two external `<script>` tags in upstream `index.html` (Chromecast sender on http, Apple
  Sign-in on https) — the http one is blocked by `OriginPolicy`; Apple's https script is
  allowed by the https rule but unused.
- Upstream stremio-web declares core-web 0.71.2 while we ship 0.72.0 (overlay documented).
