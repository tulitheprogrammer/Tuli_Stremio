# External Module Security Audit

Date: 2026-12-26. Scope: every third-party module that ends up in the shipped APK or in the
shipped web bundle, plus the modules used to build them.

Tooling: `osv-scanner 2.8.1` (offline-free download from the official release, SHA-256 verified)
against OSV.dev, the GitHub Advisory database and RUSTSEC; Gradle `dependencyInsight` /
`dependencies` for the Android runtime classpath; `cargo tree --target aarch64-linux-android`
for the exact Rust graph compiled into `libstream_server.so`; a pnpm production-closure walk of
`pnpm-lock.yaml`. Raw evidence: `docs/security-evidence/` (`osv-raw.json`,
`reachable-crates-before.txt`), plus OSV queries in the session logs.

## 1. Dependency inventory (what is shipped)

| Ecosystem | Artifact | Lockfile | Size | Shipped? |
|---|---|---|---|---|
| Rust | `libstream_server.so` (server + enginefs, `librqbit`, 3 ABIs) | `vendor/stream-server/Cargo.lock` | 1080 pkgs → **547 reachable** crates | yes (all ABIs) |
| Rust→WASM | `stremio_core_web_bg.wasm` | `upstream/stremio-core/Cargo.lock` | 214 pkgs → **163 reachable** | yes (in `assets/web`) |
| npm (JS) | webpack bundle `main.js`/`worker.js` | `upstream/stremio-web/pnpm-lock.yaml` | 1129 pkgs → **112 prod closure** | yes |
| Gradle/Maven | androidx + media3 + coroutines | resolved via `releaseRuntimeClasspath` | **162 artifacts / 130 unique GA** | yes (R8 minified) |
| Android AAR | `rustls-platform-verifier-0.1.1.aar` | vendored file, official crate Kotlin component | 9 KB, 5 JVM classes | yes |
| Build-only | pnpm devDependencies, webpack, babel, cargo build-deps, Gradle plugins | — | — | **no** — excluded from the shipped scope |

Reachability method:
- Rust: `cargo tree --target aarch64-linux-android --no-default-features --features librqbit -p server -e normal --prefix none` (patched tree) → 547 crate versions actually compiled into `libstream_server.so`. Feature-gated crates (`libtorrent`, `tao`, `settings-gui`, desktop-only deps) are not in this set.
- WASM: `cargo tree --target wasm32-unknown-unknown --prefix none` in `stremio-core-web` → 163 crates.
- npm: walk of `importers['.'].dependencies` + their `dependencies`/`optionalDependencies` in `snapshots` → 112 packages (build-only devDependencies excluded).
- Gradle: `./gradlew :app:dependencies --configuration releaseRuntimeClasspath` (most constraining runtime config; R8 strips unused classes, e.g. guava is present in debug but absent from release dexes).

## 2. Findings before remediation (OSV)

| Scope | Vulnerable package entries | Notes |
|---|---|---|
| `vendor/stream-server/Cargo.lock` (all 1080 pkgs) | 48 | 32 reachable in the Android `librqbit` graph |
| `upstream/stremio-core/Cargo.lock` (214) | 10 | 5 reachable in wasm32 graph |
| `upstream/stremio-web/pnpm-lock.yaml` (1129) | 46 | 5 in the 112-pkg production closure; 41 dev/build-only |
| Gradle runtime classpath (162) | 1 | `com.google.guava:guava:33.3.1-android` (GHSA-xxph-c9ww-hj94) |

Full raw list: `docs/security-evidence/osv-raw.json`. 269 unique advisory/package pairs in
total across all lockfiles, 95 of them in lockfiles that include build-only/uncompiled crates.

## 3. Remediations applied

All fixes are isolated patches applied only during the build and reverted on exit; no upstream
submodule file is permanently modified.

### 3.1 Rust (`patches/stream-server/0007-dependency-advisory-upgrades.patch`)

`cargo update --precise` / Cargo.toml bumps, plus a two-line `zip` 9 API change in
`server/src/ffmpeg_setup.rs`:

| Crate | Before | After | Advisories cleared |
|---|---|---|---|
| `zip` | 8.6.0 | 9.10.1 | 13 (RUSTSEC-2026-0367/0368/0369/0429/0545/0546/0547/0548, GHSA-m665/g7v9/9hj8/8hxf/hjqx) |
| `rustls` | 0.23.41 | 0.23.49 | 8 (RUSTSEC-2026-0285/0346/0348/0349, GHSA-w44r/h2v8/c8m5/2mjx) |
| `rustls-webpki` | 0.103.13 | 0.103.17 | RUSTSEC-2026-0382 |
| `zstd` / `zstd-safe` / `zstd-sys` | 0.13.3 / 7.2.4 / 2.0.16 | 0.14.6 / 8.5.0 / 2.2.1 | 13 (RUSTSEC-2026-0391, 0395–0406, 0410) |
| `quick-xml` | 0.40.1 | 0.41.0 | RUSTSEC-2026-0194, 0195 |
| `serde_json` | 1.0.150 | 1.0.157 | RUSTSEC-2026-0649/0650/0659 |
| `serde_bencode` | 0.2.4 | 0.2.5 | RUSTSEC-2026-0715 |
| `h2` | 0.4.15 | 0.4.21 | RUSTSEC-2026-0258 |
| `tokio` | 1.52.3 | 1.54.2 | RUSTSEC-2026-0386 |
| `url` | 2.5.8 | 2.5.9 | RUSTSEC-2026-0592 |
| `cxx` | 1.0.194 | 1.0.206 | RUSTSEC-2026-0202 |
| `cookie` | 0.18.1 | 0.18.4 | RUSTSEC-2026-0594, GHSA-8wcq |
| `lru` | 0.18.0 | 0.18.2 | RUSTSEC-2026-0253 |
| `crossbeam-epoch` | 0.9.18 | 0.9.21 | RUSTSEC-2026-0204 |
| `event-listener` | 5.4.1 | 5.4.2 | RUSTSEC-2026-0221 |
| `anyhow` | 1.0.102 | 1.0.105 | RUSTSEC-2026-0190 |
| `ctutils` | 0.4.2 | 0.4.4 | RUSTSEC-2026-0385 |
| `rustix` | 1.1.4 | 1.1.6 | RUSTSEC-2026-0486 |

Notable side effect: after dependency updates armeabi-v7a no longer links `libc++_shared.so`
(only arm64-v8a and x86_64 do); `scripts/build-server-android.sh` and `verify-apk.sh` now
check the ELF NEEDED list per ABI instead of assuming it. A clean target-dir rebuild is
required when switching `cxx` versions (stale `cxxbridge1$<N>$` symbols otherwise fail
`dlopen` — observed and fixed during verification; always rebuild clean after this patch).

### 3.2 Rust→WASM (`patches/stremio-core/0001-dependency-advisory-upgrades.patch`)

`Cargo.lock` only: `serde_bencode 0.2.4→0.2.5` (RUSTSEC-2026-0715), `serde_with 3.16.1→3.21.0`
(GHSA-7gcf-g7xr-8hxj). Applied temporarily by `scripts/build-web-assets.sh`.

### 3.3 npm production closure (`patches/stremio-web/0001-npm-advisory-upgrades.patch`)

`pnpm-workspace.yaml` overrides + `react-router-dom`/`react-router` 6.30.6 (latest 6.x) +
regenerated `pnpm-lock.yaml`:

| Package | Before | After | Effect |
|---|---|---|---|
| `qs` | 6.15.1 | 6.17.2 | clears 4 advisories (GHSA-4mjr/6pq8/q8mj/x5fp) |
| `@remix-run/router` | 1.23.0 | 1.23.4 | clears GHSA-2j2x-hqr9-3h42, GHSA-2w69-qvjg-hvjx |
| `@babel/runtime` | 7.24.1 (from core-web 0.71.2 stub) | 7.29.2 (one copy) | clears GHSA-968p-4wvh-cqc8 |
| `react-router` | 6.30.0 | 6.30.6 | reduces 6 advisories → 4 (GHSA-2j2x and GHSA-9jcx fixed in 6.30.x) |

### 3.4 Gradle (`android/app/build.gradle.kts`)

`resolutionStrategy.force("com.google.guava:guava:33.8.0-android")` — media3-common pulls
33.3.1-android which is affected by GHSA-xxph-c9ww-hj94 (uncontrolled allocation during Java
deserialization of CompactHashMap/CompactHashSet/MapMakerInternalMap). First fixed release is
33.7.2-android. Note R8 removes guava from the release dex anyway (verified: 0
`Lcom/google/common/...` classes in `app-arm64-v8a-release.apk`, present in debug), but the
debug APK and unminified builds now use the fixed version too.

## 4. Post-remediation state (reachable, shipped)

| Scope | Reachable vulnerable entries | Breakdown |
|---|---|---|
| Rust → `libstream_server.so` | **12** (was 32) | 10 unmaintained-only informational; 2 with soundness/DoS advisories and no fixed release |
| Rust → WASM | **2** (was 5) | `chrono` unmaintained; `derivative` unmaintained. `serde_bencode` and `serde_with` cleared; `fxhash` no longer in the graph |
| npm production closure | **2** (was 5) | `react-router 6.30.6` (4 advisories), `i18next 24.2.3` (1 advisory) |
| Gradle runtime | **0** (was 1) | guava pinned to 33.8.0-android |
| npm dev/build-only | 41 | not shipped; left to upstream |

### 4.1 Accepted / unresolved (with reasoning)

| Package | Advisory | Why not fixed | Reachability assessment |
|---|---|---|---|
| `react-router 6.30.6` | GHSA-337j-9hxr-rhxg (constructor injection in `deserializeErrors`, SSR only), GHSA-7m2v-44vx-v55w / GHSA-wrjc-x8rr-h8h6 / GHSA-x8j4-g9rr-8j87 (open redirect via `redirect()` / `<Link>` / `navigate`), | Fixed in 7.18.x only (breaking major: `react-router-dom` merged into `react-router`, API changes). No 6.x release fixes them. | The app uses `HashRouter` with app-internal paths; `redirect()`/`deserializeErrors` are not used by stremio-web source (grep) — client-side routing only. External links are intercepted by `OriginPolicy.shouldOverrideUrlLoading` and opened in the system browser; the WebView cannot navigate to an external origin. |
| `i18next 24.2.3` | GHSA-6jcc-5g8w-32mx (prototype-chain recursion in `deepExtend` via `addResourceBundle(..., deep=true, overwrite=true)`) | Fixed in 26.3.4 (major; last 24.x is 24.2.3). | `addResourceBundle` is never called: `src/index.js` passes a static local `resources` object at `init`. Attacker-controlled data never reaches `deepExtend`. |
| `quick-xml 0.37.5` (via `librqbit-upnp 1.0.0`) | RUSTSEC-2026-0194 (quadratic duplicate-attribute check), RUSTSEC-2026-0195 (namespace allocation) | `librqbit 8.1.1` pins `librqbit-upnp ^1` which pins `quick-xml ^0.37`; `cargo update -p quick-xml@0.37.5 --precise 0.41.0` is rejected by semver. Would need forking `librqbit-upnp`/`librqbit`. | XML parsed is only the router's UPnP port-forwarding SOAP response on the local network (not internet-facing). The server's own NZB parsing uses quick-xml 0.41.0 (fixed). Accepted risk; note in README. |
| `fast-float 0.2.0` (via `boa_engine 0.19.1` ← `rusty_ytdl 0.7.4`) | RUSTSEC-2024-0379, RUSTSEC-2025-0003, GHSA-x8jh-xj3x-gx3c, GHSA-8655-xgh5-5vvq (soundness: bound-check segfault) | No fixed release exists (`cargo update` finds none; newest 0.2.0). | Used by boa's JS parser when `rusty_ytdl` parses YouTube player JS fetched from youtube.com. A malformed response could crash the process (DoS), not memory corruption in a trusted context. Accepted risk pending upstream fix. |
| `backoff`, `bincode` ×2, `chrono`, `crypto-hash`, `derivative`, `fxhash`, `instant`, `paste`, `proc-macro-error` | unmaintained-only (RUSTSEC-2025-0012, 0141, 2026-0543, 2025-0060, 2024-0388, 2025-0057, 2024-0384, 2024-0436, 2024-0370) | No fixed version by definition; replacement requires code changes in upstream crates. | Informational: unmaintained status, no known vulnerability. No `cargo audit` "vulnerability" severity. |
| Dev/build-only npm (41 pkgs: webpack-dev-server, svgo, babel 7.24, minimatch, brace-expansion, etc.) | many | Not shipped in the APK; only used at build time on the maintainer's machine. | Out of the shipped attack surface; documented and left to upstream. |

## 5. Verification after remediation

- `osv-scanner` re-run on the patched lockfiles confirms the counts in §4.
- Server rebuilt clean for all 3 ABIs (`scripts/build-server-android.sh`), staged, and the
  APKs rebuilt: `assembleDebug`, `assembleDebugAndroidTest`, `assembleRelease` (R8), all
  successful.
- All 4 release APKs pass `scripts/verify-apk.sh` (static audit + per-ABI NEEDED check +
  no telemetry SDK + zipalign + signature).
- Debug APK passes `--adb` smoke on API 35 and API 24 emulators; the 5 instrumented JNI
  tests pass on both (`OK (5 tests)`).
- `scripts/sync-upstream.sh --check-patches` validates the full series (stream-server 0001–
  0007, stremio-core 0001, stremio-web 0001).

## 6. Re-audit instructions

```bash
export PATH="$HOME/.local/bin:$PATH"   # osv-scanner 2.8.1
# 1) raw scan of pinned upstream lockfiles
osv-scanner scan source \
  -L vendor/stream-server/Cargo.lock -L upstream/stremio-core/Cargo.lock \
  -L upstream/stremio-web/pnpm-lock.yaml --format json > reports/osv-raw.json
# 2) reachable Rust crates (apply patches first, as build-server-android.sh does)
(cd vendor/stream-server && cargo tree --target aarch64-linux-android \
   --no-default-features --features librqbit -p server -e normal --prefix none) > crates.txt
# 3) Gradle runtime classpath
(cd android && ./gradlew -q :app:dependencies --configuration releaseRuntimeClasspath)
```

Raw OSV data from the pre-remediation scan is kept in `docs/security-evidence/osv-raw.json`
for diffing.
