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
| `patches/stream-server/0001-avoid-system-openssl-on-android.patch` | Replace `reqwest` (blocking, native-tls) in `server/Cargo.toml` with `rustls-tls` and make `native-tls` / `tokio-native-tls` **not** use the system OpenSSL on Android (use `vendored` OpenSSL on Android only). Needed because `openssl-sys` cannot find a cross-compiled OpenSSL ≥ 3.x for `aarch64-linux-android`/`x86_64-linux-android` on a clean macOS/CI host and the pure-Rust `librqbit` backend should not need OpenSSL when not requested. |
