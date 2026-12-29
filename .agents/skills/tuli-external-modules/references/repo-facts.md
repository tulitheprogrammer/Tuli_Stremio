# Tuli Stremio repo facts for external-module alignment

## Pinned submodules (`pins.env`)

| Path | Upstream | Pin (2026-12-26) | License |
|---|---|---|---|
| `upstream/stremio-core` | `Stremio/stremio-core` | `stremio-core-web-v0.72.0` (`e0b1862f…`) | MIT |
| `upstream/stremio-web` | `Stremio/stremio-web` | `v6.3.2` (`5306f4e3…`) | GPL-2.0 |
| `vendor/stream-server` | `stremio-native/stream-server` | `v0.1.8` (`4f29c489…`) | MIT |

- Pins are verified by `scripts/sync-upstream.sh` (checks HEAD + gitlink against `pins.env`).
- **Never edit a submodule file in place.** Changes go into `patches/<submodule>/NNNN-*.patch`
  and are applied only during a build (`build-server-android.sh`, `build-web-assets.sh`),
  then reverted. `scripts/sync-upstream.sh --check-patches` replays the whole series on a
  throwaway export.
- `docs/upstream-patches.md` is the patch ledger; add a row for every new/changed patch.

## Patch series

- `patches/stream-server/` — 0001…0008 (Android build fixes + `0007-dependency-advisory-upgrades.patch`
  Rust lockfile bumps + `0008-librqbit-wait-for-initialization.patch`).
- `patches/stremio-web/` — `0001-npm-advisory-upgrades.patch` (pnpm overrides + regenerated
  `pnpm-lock.yaml`), `0002-remove-series-search-input.patch` (TV).
- `patches/stremio-core/` — `0001-dependency-advisory-upgrades.patch`.

## Toolchain (docs/build-environment.md)

- JDK 21 (`/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home`), Gradle 9.5.1
  wrapper, AGP 9.2.0 (built-in Kotlin — do not add the kotlin plugin).
- Android SDK platform 37 / build-tools 37.0.0 / NDK 29.0.13846066 at
  `~/.local/share/tuli-android-sdk` (`ANDROID_HOME`).
- Rust stable + `aarch64-linux-android`, `x86_64-linux-android`, `armv7-linux-androideabi`,
  `wasm32-unknown-unknown`, `cargo-ndk`, `wasm-pack`; Node 22 + pnpm 11.8.0; GNU sed.

## Audit tooling

- `osv-scanner` 2.8.1 at `~/.local/bin/osv-scanner`. Raw pre-remediation data lives in
  `docs/security-evidence/osv-raw.json` and `docs/security-evidence/reachable-crates-before.txt`.
- Shipped scopes: `vendor/stream-server/Cargo.lock`, `upstream/stremio-core/Cargo.lock`,
  `upstream/stremio-web/pnpm-lock.yaml`, Gradle `releaseRuntimeClasspath`, and
  `android/app/libs/rustls-platform-verifier-0.1.1.aar`.
- Remediation patterns already in the repo: Rust lockfile patch, Gradle
  `resolutionStrategy.force("com.google.guava:guava:33.8.0-android")`, npm `pnpm.overrides`.
- `scripts/audit-modules.sh` snapshots the OSV counts per lockfile and can diff two runs.

## Build + verify commands

```bash
scripts/sync-upstream.sh --check-patches
scripts/build-server-android.sh --abi arm64-v8a --abi x86_64 --abi armeabi-v7a
scripts/build-web-assets.sh                    # flags: --skip-core --skip-web
cd android && ./gradlew --no-daemon :app:testDebugUnitTest :app:assembleDebug
scripts/verify-apk.sh android/app/build/outputs/apk/debug/app-universal-debug.apk --allow-debug-id
```

## TV / debugging

- Device: `adb connect 192.168.31.205:5555` (if it says `unauthorized`, accept the prompt on
  the TV or reconnect). Debug app id `com.stremio.mobile.debug`.
- WebView remote debugging: `adb forward tcp:9222 localabstract:webview_devtools_remote_<pid>`
  (find the socket name in `/proc/net/unix`), then CDP to `http://127.0.0.1:9222/json`.
- `adb shell input keyevent KEYCODE_DPAD_*` drives the remote; `KEYCODE_DPAD_CENTER` = OK.

## GitHub workflow

- `gh` is authenticated as `tulitheprogrammer`. The OAuth token carries `repo`, `gist`,
  `read:org`, `admin:public_key` — **not** `workflow`, so pushing a branch that adds or edits
  `.github/workflows/*` is rejected over HTTPS. Options: `gh auth refresh -h github.com -s workflow`
  (interactive) or have the user add the workflow file. SSH push currently fails
  (`Permission denied (publickey)`).
- Flow: `gh issue create` → `git checkout -b fix/<n>-<slug>` → commit → push →
  `gh pr create --base main` with `Closes #<n>` → merge when checks green → confirm closed.
