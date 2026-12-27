#!/usr/bin/env bash
# build-web-assets.sh — build upstream/stremio-core's WASM bridge (stremio-core-web),
# overlay it on upstream/stremio-web's install tree, produce a deterministic
# offline webpack bundle, inject the runtime config, and copy the bundle into
# android/app/src/main/assets/web with an integrity manifest.
#
# Usage:
#   scripts/build-web-assets.sh            # full pipeline (core-web + web + stage)
#   scripts/build-web-assets.sh --skip-core  # reuse existing core-web dist/ (if present)
#   scripts/build-web-assets.sh --skip-web   # reuse existing upstream/stremio-web/build
#
# Prerequisites (see docs/build-environment.md):
#   - Node >= 22, pnpm 11.x (corepack), Rust with wasm32-unknown-unknown + wasm-pack
#   - GNU sed on macOS (brew install gnu-sed) for stremio-core-web/scripts/build.sh
#
# Environment overrides:
#   CORE_WEB_VERSION  expected package version of the built core-web (default: tag of pinned core)
#   SERVICE_WORKER_DISABLED (always true for the offline bundle)
#   SENTRY_DSN        (always empty: telemetry-free)
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source=../pins.env
source "$ROOT/pins.env"

CORE_DIR="$ROOT/upstream/stremio-core"
CORE_WEB_DIR="$CORE_DIR/stremio-core-web"
WEB_DIR="$ROOT/upstream/stremio-web"
STAGE_DIR="$ROOT/android/app/src/main/assets/web"
INJECT_DIR="$ROOT/wrapper/web-inject"
SKIP_CORE=0
SKIP_WEB=0
while [ $# -gt 0 ]; do
  case "$1" in
    --skip-core) SKIP_CORE=1 ;;
    --skip-web) SKIP_WEB=1 ;;
    -h|--help) sed -n '2,18p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "build-web-assets: unknown argument: $1" >&2; exit 2 ;;
  esac
  shift
done

die()  { echo "build-web-assets: ERROR: $*" >&2; exit 1; }
note() { echo "==> $*"; }

for t in node pnpm python3; do command -v "$t" >/dev/null 2>&1 || die "missing tool: $t"; done
node_major="$(node -p 'process.versions.node.split(".")[0]')"
[ "$node_major" -ge 22 ] || die "stremio-web needs Node >= 22 (found $(node --version))"
pnpm --version >/dev/null 2>&1 || die "pnpm not working (corepack enable && corepack prepare pnpm@11.8.0 --activate)"
[ -d "$CORE_WEB_DIR" ] && [ -d "$WEB_DIR" ] || die "submodules not checked out (git submodule update --init --depth 1)"
[ -f "$INJECT_DIR/config.js" ] || die "missing $INJECT_DIR/config.js"

# --- 1. Build stremio-core-web WASM bridge ------------------------------------------------
CORE_WEB_VERSION="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["version"])' "$CORE_WEB_DIR/package.json")"
if [ "$SKIP_CORE" = "0" ]; then
  # Same isolated-patch policy as vendor/stream-server: apply the advisory-upgrade patches to
  # the submodule only for the duration of the build, then restore it on exit. The patches
  # only touch upstream/stremio-core/Cargo.lock (dependency versions, no source changes).
  shopt -s nullglob
  CORE_PATCHES=("$ROOT"/patches/stremio-core/*.patch)
  shopt -u nullglob
  if [ "${#CORE_PATCHES[@]}" -gt 0 ]; then
    git -C "$CORE_DIR" diff --quiet \
      || die "upstream/stremio-core has local modifications; refusing to apply patches (run: git -C upstream/stremio-core checkout -- .)"
    restore_core_patches() { git -C "$CORE_DIR" checkout -- . 2>/dev/null || true; }
    trap restore_core_patches EXIT
    for cp in "${CORE_PATCHES[@]}"; do
      git -C "$CORE_DIR" apply --whitespace=nowarn "$cp" || die "patch does not apply: $cp"
      note "Applied $(basename "$cp") to stremio-core (restored on exit)"
    done
  fi
  need_wasm_pack="$(command -v wasm-pack || true)"
  [ -n "$need_wasm_pack" ] || die "wasm-pack not found (cargo install wasm-pack --locked)"
  # stremio-core-web/scripts/build.sh calls 'sed -i' with GNU syntax (no backup suffix).
  # On macOS BSD sed fails there, so make GNU sed first in PATH when available.
  if command -v gsed >/dev/null 2>&1; then
    export PATH="$(dirname "$(command -v gsed)"):$PATH"
  elif [ "$(uname -s)" = "Darwin" ]; then
    [ -x /opt/homebrew/opt/gnu-sed/libexec/gnubin/sed ] && export PATH="/opt/homebrew/opt/gnu-sed/libexec/gnubin:$PATH"
  fi
  if [ "$(uname -s)" = "Darwin" ]; then
    sed -e 's/x/x/' </dev/null >/dev/null 2>&1
    sed --version >/dev/null 2>&1 || die "GNU sed required on macOS for stremio-core-web/scripts/build.sh (brew install gnu-sed)"
  fi
  note "Building stremio-core-web v$CORE_WEB_VERSION (wasm-pack, release + legacy)"
  [ -d "$CORE_WEB_DIR/node_modules" ] || (cd "$CORE_WEB_DIR" && npm ci >/dev/null)
  (cd "$CORE_WEB_DIR" && sh ./scripts/build.sh > "$ROOT/.build-core-web.log" 2>&1) \
    || { echo "--- last 30 lines of .build-core-web.log" >&2; tail -30 "$ROOT/.build-core-web.log" >&2; die "stremio-core-web build failed"; }
  [ -f "$CORE_WEB_DIR/dist/bridge.js" ] || die "core-web dist/bridge.js missing after build"
else
  note "Skipping stremio-core-web build (--skip-core)"
fi
[ -f "$CORE_WEB_DIR/dist/modern/stremio_core_web_bg.wasm" ] || die "stremio-core-web dist missing: build without --skip-core first"

# --- 2. Install stremio-web deps & overlay the locally built bridge ------------------------
# Advisory upgrades for the production npm closure (pnpm overrides in pnpm-workspace.yaml +
# react-router-dom 6.30.6 in package.json + regenerated pnpm-lock.yaml). Applied to the
# submodule only for the duration of the build, then restored on exit (same policy as
# patches/stream-server and patches/stremio-core). Only the lockfile/overrides change.
shopt -s nullglob
WEB_PATCHES=("$ROOT"/patches/stremio-web/*.patch)
shopt -u nullglob
if [ "${#WEB_PATCHES[@]}" -gt 0 ]; then
  git -C "$WEB_DIR" diff --quiet \
    || die "upstream/stremio-web has local modifications; refusing to apply patches (run: git -C upstream/stremio-web checkout -- .)"
  restore_web_patches() { git -C "$WEB_DIR" checkout -- . 2>/dev/null || true; }
  trap restore_web_patches EXIT
  for wp in "${WEB_PATCHES[@]}"; do
    git -C "$WEB_DIR" apply --whitespace=nowarn "$wp" || die "patch does not apply: $wp"
    note "Applied $(basename "$wp") to stremio-web (restored on exit)"
  done
  # The lockfile changed, so node_modules must be refreshed against it.
  (cd "$WEB_DIR" && pnpm install --frozen-lockfile > "$ROOT/.build-web-install.log" 2>&1) \
    || { tail -20 "$ROOT/.build-web-install.log" >&2; die "pnpm install failed"; }
else
  [ -d "$WEB_DIR/node_modules" ] || (cd "$WEB_DIR" && pnpm install --frozen-lockfile > "$ROOT/.build-web-install.log" 2>&1) \
    || { tail -20 "$ROOT/.build-web-install.log" >&2; die "pnpm install failed"; }
fi

# Audit: upstream stremio-web@v6.3.2 declares 0.71.2 in package.json; we ship the pinned
# core-web (CORE_WEB_TAG). Overlay the locally built package (dist + package.json) so the
# bundle uses the pinned core. This only touches node_modules, never upstream sources.
installed_core_version="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["version"])' "$WEB_DIR/node_modules/@stremio/stremio-core-web/package.json")"
if [ "$installed_core_version" != "$CORE_WEB_VERSION" ]; then
  note "Overlaying @stremio/stremio-core-web $installed_core_version -> $CORE_WEB_VERSION (from pinned core)"
  rm -rf "$WEB_DIR/node_modules/@stremio/stremio-core-web/dist"
  mkdir -p "$WEB_DIR/node_modules/@stremio/stremio-core-web"
  cp -R "$CORE_WEB_DIR/dist" "$WEB_DIR/node_modules/@stremio/stremio-core-web/dist"
  cp "$CORE_WEB_DIR/package.json" "$WEB_DIR/node_modules/@stremio/stremio-core-web/package.json"
else
  note "@stremio/stremio-core-web already at $CORE_WEB_VERSION"
fi

# --- 3. Build the webpack production bundle -------------------------------------------------
if [ "$SKIP_WEB" = "0" ]; then
  note "Building stremio-web production bundle (telemetry-free, service worker disabled)"
  rm -rf "$WEB_DIR/build"
  (cd "$WEB_DIR" && SERVICE_WORKER_DISABLED=true SENTRY_DSN= pnpm exec webpack --mode production > "$ROOT/.build-web.log" 2>&1) \
    || { echo "--- last 40 lines of .build-web.log" >&2; tail -40 "$ROOT/.build-web.log" >&2; die "webpack build failed"; }
  grep -q "compiled successfully\|compiled with" "$ROOT/.build-web.log" || die "webpack did not report success"
else
  note "Skipping webpack build (--skip-web)"
fi
[ -f "$WEB_DIR/build/index.html" ] || die "stremio-web/build/index.html missing"
# Workbox (webpack WorkboxPlugin.GenerateSW) always emits service-worker.js even when the
# app runtime has SERVICE_WORKER_DISABLED=true baked in, which makes useServiceWorkerUpdater
# return early and never register it. We remove the generated file from the staged copy so
# the Android WebView host cannot accidentally install an offline-caching worker that would
# shadow app updates, and so no stale-cache update path exists.
rm -f "$WEB_DIR/build/service-worker.js" "$WEB_DIR/build/service-worker.js.map"

# --- 4. Stage into Android assets + inject runtime config (no upstream mutation) -----------
note "Staging assets to android/app/src/main/assets/web"
rm -rf "$STAGE_DIR"
mkdir -p "$STAGE_DIR"
cp -R "$WEB_DIR/build/." "$STAGE_DIR/"
mkdir -p "$STAGE_DIR/tuli"
cp "$INJECT_DIR/config.js" "$STAGE_DIR/tuli/config.js"
cp "$INJECT_DIR/bridge.js" "$STAGE_DIR/tuli/bridge.js"
cp "$INJECT_DIR/qrlogin.js" "$STAGE_DIR/tuli/qrlogin.js"
cp "$INJECT_DIR/tvremote.js" "$STAGE_DIR/tuli/tvremote.js"
cp "$WEB_DIR/LICENSE.md" "$STAGE_DIR/tuli/LICENSE-stremio-web-GPL-2.0.md"
cp "$CORE_DIR/LICENSE.md" "$STAGE_DIR/tuli/LICENSE-stremio-core-MIT.md"

# Inject <script> tags for the runtime config + bridge before the first module script.
# index.html is webpack output; this edit happens on the staged copy only.
python3 - "$STAGE_DIR/index.html" <<'PY'
import sys, pathlib
p = pathlib.Path(sys.argv[1]); s = p.read_text()
inject = '<script src="tuli/config.js"></script>\n    <script src="tuli/bridge.js"></script>\n    <script src="tuli/qrlogin.js"></script>\n    <script src="tuli/tvremote.js"></script>\n    '
if 'tuli/config.js' not in s:
    # insert right after <div id="app"></div>
    marker = '<div id="app"></div>'
    if marker not in s:
        raise SystemExit('index.html: #app marker not found')
    s = s.replace(marker, marker + '\n    ' + inject.rstrip() + '\n', 1)
p.write_text(s)
PY

# Drop source maps from the shipped assets (size + no source disclosure in APK).
find "$STAGE_DIR" -name '*.map' -delete

# aapt2 silently drops asset paths whose components start with '_' or '.' (e.g. upstream's
# .well-known/apple-app-site-association). Fail loudly instead of shipping a bundle with
# missing files.
bad_paths="$(cd "$STAGE_DIR" && find . -type f | sed 's|^\./||' | awk -F/ '{for(i=1;i<=NF;i++) if ($i ~ /^[_.]/) print}')"
if [ -n "$bad_paths" ]; then
  echo "WARN: dropping asset paths aapt2 would silently omit:"
  printf '%s\n' "$bad_paths" | sed 's/^/  - /'
  (cd "$STAGE_DIR" && find . -type f | sed 's|^\./||' | awk -F/ '{for(i=1;i<=NF;i++) if ($i ~ /^[_.]/) {print; break}}') | while IFS= read -r rel; do rm -f "$STAGE_DIR/$rel"; done
  find "$STAGE_DIR" -type d -empty -delete
  # index.html must not reference a dropped file (upstream's apple-app-site-association is not
  # referenced by index.html; guard anyway).
  if grep -q '\.well-known' "$STAGE_DIR/index.html"; then die "index.html references a dropped .well-known asset"; fi
fi

# Workbox helper chunks (e.g. workbox-<hash>.js) belong to the generated service worker, which
# is disabled and not shipped. Remove them so no offline-cache worker code reaches the APK.
find "$STAGE_DIR" -maxdepth 1 -name 'workbox-*.js' -delete

# Remove external script references / verify no third-party script gets loaded from CDN.
python3 - "$STAGE_DIR/index.html" <<'PY'
import sys, re, pathlib
t = pathlib.Path(sys.argv[1]).read_text()
external = re.findall(r'<script[^>]+src="(https?:)?//[^"]+"', t)
if external:
    print(f"WARN: index.html still references external scripts {external} (blocked at runtime by WebView allowlist)")
print("index.html external script count:", len(external))
PY

# --- 5. Integrity manifest + determinism check ---------------------------------------------
note "Writing asset manifest"
python3 - "$STAGE_DIR" <<'PY'
import sys, hashlib, pathlib
root = pathlib.Path(sys.argv[1])
lines = []
for f in sorted(p for p in root.rglob('*') if p.is_file()):
    rel = f.relative_to(root).as_posix()
    if rel == 'manifest.sha256':
        continue
    h = hashlib.sha256(f.read_bytes()).hexdigest()
    lines.append(f"{h}  {rel}")
(root / 'manifest.sha256').write_text("\n".join(lines) + "\n")
total = sum(f.stat().st_size for f in root.rglob('*') if f.is_file())
print(f"manifest.sha256: {len(lines)} files, {total/1024/1024:.1f} MiB")
PY

# Sanity checks on the staged bundle.
[ -f "$STAGE_DIR/tuli/config.js" ] || die "injected config missing"
[ -f "$STAGE_DIR/tuli/qrlogin.js" ] || die "injected qrlogin.js missing"
[ -f "$STAGE_DIR/tuli/tvremote.js" ] || die "injected tvremote.js missing"
grep -q "11470" "$STAGE_DIR/tuli/config.js" || die "config.js does not mention the loopback streaming server port"
wasm_count="$(find "$STAGE_DIR" -name '*.wasm' | wc -l | tr -d ' ')"
[ "$wasm_count" -ge 1 ] || die "no .wasm in staged bundle (core bridge missing)"
[ ! -f "$STAGE_DIR/service-worker.js" ] || die "service-worker.js present in staged bundle"
if grep -q "serviceWorker.register\|new Workbox(" "$STAGE_DIR"/\*/scripts/main.js 2>/dev/null; then
  # Not fatal by itself (the code is guarded by the baked-in SERVICE_WORKER_DISABLED=true
  # check), but make the audit explicit in the build output.
  echo "  NOTE: bundle contains guarded Workbox code; SERVICE_WORKER_DISABLED must be true at runtime"
  grep -o "SERVICE_WORKER_DISABLED[^,;)]*" "$STAGE_DIR"/\*/scripts/main.js | head -2 || true
fi
if [ "$(uname -s)" = "Darwin" ]; then
  du -sh "$STAGE_DIR"
fi
note "Web assets staged: $STAGE_DIR"
