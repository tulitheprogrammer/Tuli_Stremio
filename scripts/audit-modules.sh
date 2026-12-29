#!/usr/bin/env bash
# audit-modules.sh — OSV security snapshot for Tuli Stremio's shipped external modules.
#
# Used by the tuli-external-modules skill: run BEFORE adopting an upstream/dependency
# change and again AFTER remediation. Never replaces docs/security-audit.md's manual
# reachability reasoning — it just makes the numeric before/after obvious.
#
# Usage:
#   scripts/audit-modules.sh              # scan all lockfiles -> docs/security-evidence/audit-<ts>/
#   scripts/audit-modules.sh --diff       # scan + print package advisories that are NEW vs the latest snapshot
#   scripts/audit-modules.sh --quiet      # only print the summary counts
#
# Needs: osv-scanner (2.8.1 used originally), python3. Gradle scan is skipped (with a
# warning) when the Android SDK / gradlew isn't usable in this shell.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
EVID="$ROOT/docs/security-evidence"
mkdir -p "$EVID"

DIFF=0
QUIET=0
for a in "$@"; do
  case "$a" in
    --diff) DIFF=1 ;;
    --quiet) QUIET=1 ;;
    -h|--help) sed -n '2,16p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "audit-modules: unknown argument $a" >&2; exit 2 ;;
  esac
done

command -v osv-scanner >/dev/null 2>&1 || {
  echo "audit-modules: osv-scanner not found. Install 2.8.1 (SHA-256 verified) from https://github.com/google/osv-scanner/releases" >&2
  exit 1
}
command -v python3 >/dev/null 2>&1 || { echo "audit-modules: python3 not found" >&2; exit 1; }
OSV_VERSION="$(osv-scanner --version 2>&1 | awk 'NR==1{print $3}')"

TS="$(date +%Y%m%d-%H%M%S)"
OUT="$EVID/audit-$TS"
mkdir -p "$OUT"

scan_one() {
  local name="$1" lock="$2"
  if [ ! -f "$ROOT/$lock" ]; then
    echo "  SKIP $name: $lock missing (submodule not checked out?)" >&2
    return 0
  fi
  osv-scanner scan source -L "$ROOT/$lock" --format json > "$OUT/$name.json" 2> "$OUT/$name.err" || true
  [ -s "$OUT/$name.json" ] || echo "{}" > "$OUT/$name.json"
}

[ "$QUIET" = "1" ] || echo "== osv-scanner $OSV_VERSION -> $OUT"
scan_one stream-server vendor/stream-server/Cargo.lock
scan_one stremio-core  upstream/stremio-core/Cargo.lock
scan_one stremio-web   upstream/stremio-web/pnpm-lock.yaml

# Gradle classpath: only when the SDK + wrapper are usable in this shell.
GRADLE_LIST="$OUT/gradle-classpath.txt"
if [ -x "$ROOT/android/gradlew" ] && { [ -n "${ANDROID_HOME:-}" ] || [ -d "$HOME/.local/share/tuli-android-sdk" ]; }; then
  export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home}"
  export ANDROID_HOME="${ANDROID_HOME:-$HOME/.local/share/tuli-android-sdk}"
  export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$PATH"
  if [ "$QUIET" = "1" ]; then
    (cd "$ROOT/android" && ./gradlew --no-daemon -q :app:dependencies --configuration releaseRuntimeClasspath > "$GRADLE_LIST" 2>/dev/null) || true
  else
    (cd "$ROOT/android" && ./gradlew --no-daemon -q :app:dependencies --configuration releaseRuntimeClasspath > "$GRADLE_LIST" 2>/dev/null) || true
  fi
  if [ -s "$GRADLE_LIST" ]; then
    # Convert resolved GAV lines ("group:artifact:ver" possibly with " -> newver") to OSV lockfile rows.
    python3 - "$GRADLE_LIST" > "$OUT/gradle-lock.txt" <<'PY'
import re, sys
seen = set()
for line in open(sys.argv[1]):
    m = re.search(r'([\w.\-]+):([\w.\-]+):([\w.\-]+)(?: -> ([\w.\-]+))?', line)
    if not m: continue
    g, a, v, nv = m.groups()
    ver = nv or v
    if g in ('project',) or a.startswith('project'): continue
    if '->' in line and not nv:
        # e.g. "androidx.core:core:1.13.1 -> 1.17.0": take the resolved right side
        parts = line.split('->')[-1].strip().split()
        if parts: ver = parts[0]
    seen.add((g, a, ver))
for g, a, v in sorted(seen):
    print(f"{g}:{a}@{v}")
PY
    osv-scanner scan --format json --lockfile="$OUT/gradle-lock.txt" > "$OUT/gradle.json" 2> "$OUT/gradle.err" || true
    [ -s "$OUT/gradle.json" ] || echo "{}" > "$OUT/gradle.json"
  else
    [ "$QUIET" = "1" ] || echo "  WARN: gradle dependency listing failed; skipping Gradle scope" >&2
  fi
else
  [ "$QUIET" = "1" ] || echo "  WARN: Android SDK/gradlew unavailable; skipping Gradle scope" >&2
fi

python3 - "$OUT" <<'PY'
import json, sys, pathlib
out = pathlib.Path(sys.argv[1])
total_results = 0; total_pkgs = set(); total_vulns = 0
for name in ('stream-server', 'stremio-core', 'stremio-web', 'gradle'):
    p = out / f'{name}.json'
    if not p.exists(): continue
    try: d = json.loads(p.read_text() or '{}')
    except Exception: d = {}
    res = d.get('results') or []
    vulns = 0; pkgs = set()
    for r in res:
        pkgs.add((r.get('source', {}).get('path', name), r.get('package', {}).get('name', '')))
        for v in r.get('packages', []) or []:
            for vu in v.get('vulnerabilities', []) or []:
                vulns += 1
    total_results += len(res); total_pkgs |= pkgs; total_vulns += vulns
    print(f"  {name:14s} vulnerable package entries={len(res):4d}  advisory hits={vulns:4d}")
print(f"  {'TOTAL':14s} vulnerable package entries={total_results:4d}  advisory hits={total_vulns:4d}")

# Canonical flat list for --diff: "<ecosystem-ish path>|<pkg>|<advisory id>"
flat = []
for name in ('stream-server', 'stremio-core', 'stremio-web', 'gradle'):
    p = out / f'{name}.json'
    if not p.exists(): continue
    try: d = json.loads(p.read_text() or '{}')
    except Exception: continue
    for r in d.get('results') or []:
        pkg = (r.get('package') or {}).get('name') or ''
        for v in r.get('packages', []) or []:
            if v.get('package', {}).get('name'): pkg = v['package']['name']
            for vu in v.get('vulnerabilities', []) or []:
                flat.append(f"{name}|{pkg}|{vu.get('id','?')}")
flat = sorted(set(flat))
(out / 'advisories.txt').write_text('\n'.join(flat) + ('\n' if flat else ''))
print(f"  canonical advisories -> {out/'advisories.txt'} ({len(flat)})")
PY

if [ "$DIFF" = "1" ]; then
  PREV="$(ls -d "$EVID"/audit-* 2>/dev/null | grep -v "/audit-$TS$" | sort | tail -1 || true)"
  if [ -z "$PREV" ] || [ ! -f "$PREV/advisories.txt" ]; then
    echo "audit-modules: no previous snapshot to diff against" >&2
    exit 0
  fi
  echo "== new advisories since $(basename "$PREV")"
  comm -13 <(sort -u "$PREV/advisories.txt") <(sort -u "$OUT/advisories.txt") | sed 's/^/  NEW  /'
  echo "== cleared advisories since $(basename "$PREV")"
  comm -23 <(sort -u "$PREV/advisories.txt") <(sort -u "$OUT/advisories.txt") | sed 's/^/  GONE /'
fi
