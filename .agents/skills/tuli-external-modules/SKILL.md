---
name: tuli-external-modules
description: Align Tuli Stremio's external modules (the pinned upstream submodules Stremio/stremio-core, Stremio/stremio-web, stremio-native/stream-server, and the Gradle/npm/Rust dependency graphs) with their latest upstream releases, and ALWAYS security-audit before adopting any external code change. Use whenever the user asks to update / bump / sync / align / upgrade an upstream module, dependency, submodule pin, or lockfile in Tuli_Stremio, asks "what's new upstream", wants to retarget pins.env, or wants to bring in newer third-party code — even if they don't say "audit". Do not adopt an upgrade without running the pre-adoption audit and the post-adoption re-audit in this skill.
---

# Tuli Stremio — External Module Alignment (audit-gated)

This repo wraps three pinned upstream submodules and a fleet of third-party
dependencies. Upstream moves; the wrapper must follow **without ever shipping an
unaudited change**. That is why this skill exists: alignment and the security
audit are one workflow, not two. An upgrade that skips the audit is incomplete
work, and the audit happens twice — before you edit anything and after every
patch you add.

Read `references/repo-facts.md` first in a fresh session: it records the exact
submodules, pins, toolchain, build scripts and audit commands so you don't
rediscover them.

## The one rule

> **Audit → align → patch → re-audit → build/verify → PR.**
> Before adopting *any* external change (submodule bump, `cargo update`, npm
> bump, Gradle bump, new AAR), enumerate what changed and what advisories that
> newer code introduces. After remediation, re-run the scan and record the
> before/after numbers. If an advisory is reachable and has a fix, fix it; if it
> has no fix, record it as accepted risk with reachability reasoning — never
> silently ignore it.

## Step 0 — Orient

```bash
cd <repo>
scripts/sync-upstream.sh                 # verify pins + list newer upstream tags
scripts/sync-upstream.sh --changelog     # commits since the pin, per submodule
cat pins.env patches/README.md docs/upstream-patches.md | head -120
```

The pinned SHAs live in `pins.env`; the patch policy lives in
`docs/upstream-patches.md`. Read the changelog before touching anything, and
decide the minimal target: usually the newest release **tag**, not the moving
default branch.

## Step 1 — Pre-adoption security audit (mandatory)

Do this *before* retargeting a pin or bumping a dependency. Which scope is
changing decides how much you scan; the four shipped scopes are:

| Scope | Lockfile | Scan command |
|---|---|---|
| Rust (`libstream_server.so`) | `vendor/stream-server/Cargo.lock` | `osv-scanner scan source -L vendor/stream-server/Cargo.lock --format json` |
| Rust→WASM (`stremio-core-web`) | `upstream/stremio-core/Cargo.lock` | `osv-scanner scan source -L upstream/stremio-core/Cargo.lock --format json` |
| npm (bundled web app) | `upstream/stremio-web/pnpm-lock.yaml` | `osv-scanner scan source -L upstream/stremio-web/pnpm-lock.yaml --format json` |
| Gradle / Maven (Android) | resolved classpath | `(cd android && ./gradlew -q :app:dependencies --configuration releaseRuntimeClasspath)` then scan the GAV list with `osv-scanner scan --format json --lockfile=<( … )` or `osv-scanner --experimental-parse-…`; see `references/repo-facts.md` |

`scripts/audit-modules.sh` wraps these (see below). Also run the reachability
cuts so you only worry about what actually ships:

```bash
# Rust compiled into libstream_server.so (apply patches first, as build-server-android.sh does)
(cd vendor/stream-server && cargo tree --target aarch64-linux-android \
   --no-default-features --features librqbit -p server -e normal --prefix none) > crates.txt
# WASM graph
(cd upstream/stremio-core/stremio-core-web && cargo tree --target wasm32-unknown-unknown -p 2>/dev/null || true)
```

For **each** advisory that lands in the new version, decide one of:
- **Fix it now** (patch the lockfile/Cargo.toml/Gradle force to the fixed release).
- **Accepted risk** — the package is not reachable in the shipped graph, or the
  advisory does not apply to how the app uses it. Write the one-line reason in
  `docs/security-audit.md` §4.1 and keep the raw scan in `docs/security-evidence/`.

Record the pre-upgrade numbers; you will diff against them after the change.

## Step 2 — Retarget the pin(s)

```bash
scripts/sync-upstream.sh --update server vX.Y.Z   # checks out tag + rewrites pins.env (does NOT commit)
scripts/sync-upstream.sh --update web  vX.Y.Z
scripts/sync-upstream.sh --update core stremio-core-web-vX.Y.Z
```

Then `scripts/sync-upstream.sh --check-patches` — an upstream bump almost always
breaks or shifts the cumulative patch series in `patches/<submodule>/`. Rebase
those patches (`git apply` → resolve → `git diff` → regenerate the `.patch`),
never edit the submodule in place. Update `docs/upstream-patches.md` for every
patch you touch.

If a bump pulls in new transitive versions, don't stop at the pin: run the
dependency bump itself through Step 1 (the new lockfile is new external code).

## Step 3 — Post-adoption audit + remediation

Re-run the Step 1 scan against the **new** lockfiles. If any reachable package
is vulnerable with a fixed release:

- Rust: add/refresh `patches/stream-server/NNNN-dependency-advisory-upgrades.patch`
  (or the stremio-core equivalent) — bump `Cargo.lock` / `Cargo.toml` inside the
  patch only.
- Gradle: pin with `resolutionStrategy.force(...)` in `android/app/build.gradle.kts`
  and note the advisory in the comment next to it (see `guava 33.8.0-android`).
- npm: `pnpm.overrides` + regenerated `pnpm-lock.yaml` in
  `patches/stremio-web/0001-npm-advisory-upgrades.patch`.

Then `scripts/sync-upstream.sh --check-patches`, update `docs/security-audit.md`
(§3 remediations, §4 remaining accepted items) and drop the fresh scan JSON into
`docs/security-evidence/`.

## Step 4 — Build and prove it

Do not call an alignment done on "it merged". The wrapper must still build and
pass its gates:

```bash
scripts/sync-upstream.sh --check-patches
scripts/build-server-android.sh --abi arm64-v8a --abi x86_64 --abi armeabi-v7a
scripts/build-web-assets.sh            # or --skip-core / --skip-web for a fast loop
cd android && ./gradlew --no-daemon :app:testDebugUnitTest :app:assembleDebug
scripts/verify-apk.sh android/app/build/outputs/apk/debug/app-universal-debug.apk --allow-debug-id
```

For UI-affecting bumps, install on the TV (`adb install -r app/build/outputs/apk/debug/app-universal-debug.apk`)
and check a couple of routes/player (see `references/repo-facts.md` for the
device and CDP helper). If a check fails: stop, report the blocker, resolve it.

## Step 5 — Open an issue + focused PR (repo workflow)

Alignments follow the repo's GitHub flow: create an issue (`gh issue create`),
branch `fix/<n>-<slug>`, commit, push, `gh pr create` with `Closes #<n>`,
summarize the before/after audit numbers, merge when green, confirm the issue
closed. Never commit directly to `main`. See `references/repo-facts.md` for the
`gh`/git conventions and the credential gotcha (OAuth token lacks `workflow`
scope → new `.github/workflows/` files need `gh auth refresh -s workflow` or a
manual push).

## Fast path

```bash
scripts/audit-modules.sh          # pre-upgrade snapshot (all shipped scopes)
# ... do Step 2 ...
scripts/audit-modules.sh --diff   # post-upgrade: print new advisories vs the snapshot
```

If `osv-scanner` is missing, fail loudly and tell the user to install it
(`https://github.com/google/osv-scanner/releases`, SHA-256 verified, 2.8.1 used
by the original audit) — do not skip the audit.
