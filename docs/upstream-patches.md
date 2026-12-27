# Upstream Pins, Licensing Boundaries and Patch Policy

This repository is a **wrapper** around three upstream projects. No file inside a submodule is
edited in place. Anything we must change is kept either in this repository's own code
(`android/`, `wrapper/`, `scripts/`) or, when it truly has to touch upstream files, in an
isolated patch series under `patches/<submodule>/` applied at build time by
`scripts/sync-upstream.sh`.

## Pinned upstream refs

| Submodule path | Upstream | Pin | License | Why this ref |
|---|---|---|---|---|
| `upstream/stremio-core` | `Stremio/stremio-core` | tag `stremio-core-web-v0.72.0` (`e0b1862fd4b5a1f5714dba4d824ead0f580e9372`) | MIT | Latest published core-web tag at audit time. |
| `upstream/stremio-web` | `Stremio/stremio-web` | tag `v6.3.2` (`5306f4e313507787e76a7ae1060d321716996341`) | GPL-2.0 | Latest stable web release. |
| `vendor/stream-server` | `stremio-native/stream-server` | tag `v0.1.8` (`4f29c489ee38820f80166267ebc71538bf50e63d`) | MIT | Latest tag; contains the JNI entry points. |

### Audit finding: core-web version mismatch in upstream `stremio-web`

Upstream `stremio-web@v6.3.2` declares `"@stremio/stremio-core-web": "0.71.2"` in its
`package.json`, while we pin `stremio-core` at tag `stremio-core-web-v0.72.0`.
`stremio-web` has **no** committed `pnpm-lock.yaml` entry that forces 0.71.2 at install time
only if the lockfile is honoured; see `scripts/build-web-assets.sh`, which overlays the locally
built `0.72.0` bridge onto the install tree via a `pnpm.overrides` style file dependency
(`wrapper/stremio-core-web-local.json` is copied over `node_modules/@stremio/stremio-core-web/package.json`
only if its version does not match). If the UI breaks against 0.72.0, pin `stremio-core` to
`stremio-core-web-v0.71.2` instead of patching upstream.

## Upstream reality checks (verified 2026-12-26)

- `Stremio/stremio-core-kotlin` is **archived** (API: `"archived": true`, last push 2026-03-30).
  It is not a dependency of this repository in any form.
- `stremio-native/stream-server@v0.1.8` declares three JNI exports in `server/src/jni.rs`:
  `Java_com_stremio_mobile_server_JniStreamingServerController_{startServerNative,stopServerNative,getServerUrlNative}`.
  The JNI class name is **hard-coded** to `com.stremio.mobile.server.JniStreamingServerController`.
  Our Android module therefore uses application id / namespace `com.stremio.mobile` to match it
  without patching upstream.
- `JniStreamingServerController` in `stremio-native/stremio-android` is used only as a
  **reference** for JNI flags; the reference checkout lives in `refs/stremio-android` and is not
  tracked.
- `ServerConfig::binary_default()` (desktop) differs from `ServerConfig::embedded()` (used by
  the JNI entry point): `embedded()` binds `127.0.0.1`, disables TUI/tray/SSDP/updater/ctrl-c.
  The JNI path therefore has **no** SIGTERM handling; shutdown is via `stopServerNative()`.

## License compatibility

| Component | License | Obligation for the APK |
|---|---|---|
| `stremio-core`, `stremio-core-web` | MIT | Keep copyright + license text. |
| `stremio-native/stream-server` (+ `enginefs`, `async-rar`, `async-sevenz`, `stremio-runtime-stub`, `updater-helper`) | MIT (top-level LICENSE; workspace sub-crates declare no separate license field but are first-party) | Keep copyright + license text. |
| `stremio-web` | GPL-2.0 | The bundled web assets are GPL-2.0; distributing the APK with them means the **whole combined work** is effectively GPL-2.0. Ship `stremio-web/LICENSE.md`, do not add additional restrictions. |
| `@stremio/stremio-video` (bundled by stremio-web) | see `node_modules/@stremio/stremio-video/LICENSE` at build time | Included in the app's GPL-2.0 distribution. |
| Rust crates (via `cargo metadata`, `--no-default-features --features librqbit`, android target) | overwhelmingly MIT / Apache-2.0 / dual; a few MPL-2.0 (`cssparser`, `selectors`, `dtoa-short`, `option-ext`) pulled in by the `scraper` crate; **GPL-3.0 OR Slint commercial** crates (`slint*`) appear in the workspace metadata only through the desktop-only `settings-gui` member / optional GUI deps, **not** in the Android build graph (`cargo tree --target aarch64-linux-android --no-default-features --features librqbit -p server` contains no `slint`, no `tao`, no `tray-icon`). | Do not enable desktop-only members/features on Android. MPL-2.0 files remain MPL-2.0 and are compatible with GPL-2.0. |
| `openssl` (via `openssl-sys`, static) | Apache-2.0 | Comes from the `libtorrent`/`reqwest`(native-tls) chain. For the pure-Rust backend (`librqbit`) `openssl-sys` is **still** in the graph via `librqbit -> reqwest 0.12 -> native-tls -> openssl-sys`. **We patch this out** (see `patches/stream-server/0001-avoid-system-openssl-on-android.patch`). |
| libtorrent (C++, only if `--features libtorrent`) | BSD-3-Clause | Static linked; needs vcpkg cross build; not used in the default Android build. |
| `mpv-android-lib` (optional player) | MIT for the wrapper; mpv itself GPL-2.0+/LGPL | Not bundled by default; only if the optional MPV player module is enabled. |
| Media3 / ExoPlayer | Apache-2.0 | Fine. |

## Non-upstream code added by this repo

- `wrapper/web-inject/{config.js,bridge.js}` — injected into the *staged* web bundle only.
- `android/` — all Kotlin/Gradle/resource code (wrapper; MIT, see `wrapper/LICENSE`).
- `patches/stream-server/*` — the only changes to upstream Rust sources, applied during build.
- `android/app/libs/rustls-platform-verifier-0.1.1.aar` — unmodified official Kotlin component
  from the `rustls-platform-verifier-android` crate (MIT OR Apache-2.0).

## Patch policy

- New patches go in `patches/stream-server/NNNN-short-name.patch` with a header explaining the
  reason and upstream issue link if any.
- `scripts/sync-upstream.sh --check-patches` runs `git -C vendor/stream-server apply --check` for
  every patch; it never modifies a submodule's working tree.
- Patches are applied to a copy or via in-place `git apply` **only** during a build and
  reverted with `git -C ... checkout -- .` afterwards (see `scripts/build-server-android.sh`).
- The wrapper itself (Kotlin, Gradle, scripts, injected `config.js`) lives outside the
  submodules and is MIT-licensed (`wrapper/LICENSE`).

## Current patch series

| Patch | Purpose |
|---|---|
| `0001-android-vendored-openssl.patch` | Adds an Android-only `[target.'cfg(target_os = "android")'.dependencies]` entry `native-tls = { version = "0.2.14", features = ["vendored"] }` to `server/Cargo.toml`. `openssl-sys` is in the Android graph even with `--no-default-features --features librqbit` (via `server -> native-tls/tokio-native-tls` and `librqbit -> reqwest 0.12 -> native-tls`), and no cross-compiled OpenSSL exists on a clean host; `openssl-src` builds it from source with the NDK. Upstream's `libtorrent` feature additionally requires vcpkg and is not enabled by default. |
| `0002-enginefs-no-default-features.patch` | `enginefs = { path = "../enginefs", default-features = false }` in `server/Cargo.toml`: `enginefs` defaults to `libtorrent`, which pulled `libtorrent-sys` (vcpkg) into the `librqbit` build. |
| `0003-fix-librqbit-enginefs-compile.patch` | `enginefs/src/lib.rs`: `BackendEngineFS<LibrqbitBackend>::new` referenced `EngineCacheConfig` without importing it (E0425); qualify it. |
| `0004-librqbit-enginefs-api-compat.patch` | Implements the `BackendEngineFS<LibrqbitBackend>` methods that `server` calls unconditionally but upstream only implemented for `libtorrent`: `new_disk_backed`, `new_with_storage`, `update_speed_profile`, `update_torrent_settings`, `set_seeding_enabled`, `seeding_enabled`, `focus_torrent`, `resume_all_torrents`, `pause_all_torrents`, `set_streaming_mode`. |
| `0005-librqbit-dht-persistence-path.patch` | librqbit's default DHT persistence file comes from `dirs::config_dir()`, which is `None` on Android → `Session::new` fails with "error initializing persistent DHT". Pins `PersistentDhtConfig { config_filename: Some(download_dir/dht.json) }`. |
| `0006-android-rustls-platform-verifier-init.patch` | Adds `rustls-platform-verifier = "0.7.0"` (Android target) and a `context: JObject` first JNI argument to `startServerNative`, calling `rustls_platform_verifier::android::init_with_env` before starting. Without it the process aborts with "Expect rustls-platform-verifier to be initialized" on the first HTTPS request (reqwest 0.13 → rustls → platform verifier). The Kotlin `JniStreamingServerController.startServerNative` signature passes `Context`; the companion Kotlin component (`android/app/libs/rustls-platform-verifier-0.1.1.aar`, copied from the crate's local maven repo in the cargo registry, MIT OR Apache-2.0) is a Gradle dependency. Same approach as `perpetus/stream-server`. |
| `0008-librqbit-wait-for-initialization.patch` | `enginefs/src/backend/librqbit.rs`: a freshly added magnet starts in `Initializing`; `stream()` bails with "invalid state: initializing" until the initial piece check finishes, so the first stream request 404s ("get_file returned none after stream start") and the web player shows "Video is not supported" until retried. Waits (30s timeout) on `wait_until_initialized()` before streaming. |


## Dependency advisory patches (added 2026-12-26, see docs/security-audit.md)

| Patch | Target | Purpose |
|---|---|---|
| `patches/stream-server/0007-dependency-advisory-upgrades.patch` | `vendor/stream-server` | `Cargo.lock` upgrades for every reachable advisory with a fixed release (`zip` 9.10.1, `rustls` 0.23.49, `rustls-webpki` 0.103.17, `zstd*` 0.14.6, `quick-xml` 0.41.0, `serde_json` 1.0.157, `serde_bencode` 0.2.5, `h2` 0.4.21, `tokio` 1.54.2, `url` 2.5.9, `cxx` 1.0.206, `cookie` 0.18.4, `lru` 0.18.2, `crossbeam-epoch` 0.9.21, `event-listener` 5.4.2, `anyhow` 1.0.105, `ctutils` 0.4.4, `rustix` 1.1.6) plus `server/Cargo.toml` (`quick-xml`, `zip`) and a 2-line `zip` 9 API fix in `server/src/ffmpeg_setup.rs`. Requires a clean target-dir rebuild (the `cxx` symbol ABI changes). |
| `patches/stremio-core/0001-dependency-advisory-upgrades.patch` | `upstream/stremio-core` | `Cargo.lock`: `serde_bencode` 0.2.5, `serde_with` 3.21.0 (WASM graph). |
| `patches/stremio-web/0001-npm-advisory-upgrades.patch` | `upstream/stremio-web` | pnpm overrides `qs` 6.17.2, `@remix-run/router` 1.23.4, `@babel/runtime` 7.29.2; `react-router`/`react-router-dom` 6.30.6; regenerated `pnpm-lock.yaml`. |

## TV-adaptation patch (added 2026-12-27)

| Patch | Target | Purpose |
|---|---|---|
| `patches/stremio-web/0002-remove-series-search-input.patch` | `upstream/stremio-web` | `Details/Videos/Videos.tsx`: removes the episode `search videos` `<Search>` input (and its client-side filter state) from the series/season videos panel. Upstream is desktop-first: on Android TV the input received D-pad focus during normal navigation and popped the soft keyboard. |

Gradle: `com.google.guava:guava:33.8.0-android` is forced in `android/app/build.gradle.kts`
(media3-common pulls the vulnerable 33.3.1-android).

Remaining accepted items and their reachability reasoning are in `docs/security-audit.md` §4.1.
