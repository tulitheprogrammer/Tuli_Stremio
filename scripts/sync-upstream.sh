#!/usr/bin/env bash
# sync-upstream.sh — verify pinned submodule refs, show upstream changes, and
# dry-run the isolated patch series against vendor/stream-server.
#
# Usage:
#   scripts/sync-upstream.sh                 # verify pins + list newer upstream tags
#   scripts/sync-upstream.sh --changelog     # print commits between pin and upstream HEAD/tag
#   scripts/sync-upstream.sh --check-patches # git apply --check every patch (read-only)
#   scripts/sync-upstream.sh --update <core|web|server> <tag>
#                                            # retarget pins.env + submodule checkout (does NOT commit)
#   scripts/sync-upstream.sh --all           # verify + changelog + check-patches
#
# Exit codes: 0 ok, 1 pin mismatch / patch does not apply, 2 usage / missing tool.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source=../pins.env
source "$ROOT/pins.env"

die() { echo "sync-upstream: $*" >&2; exit 2; }
fail() { echo "sync-upstream: FAIL: $*" >&2; exit 1; }

need() { command -v "$1" >/dev/null 2>&1 || die "missing required tool: $1"; }
need git

cmd="${1:-verify}"
only_mode="verify"

submodules=(
  "upstream/stremio-core|core|$CORE_TAG|$CORE_SHA|https://github.com/Stremio/stremio-core.git|Stremio/stremio-core"
  "upstream/stremio-web|web|$WEB_TAG|$WEB_SHA|https://github.com/Stremio/stremio-web.git|Stremio/stremio-web"
  "vendor/stream-server|server|$SERVER_TAG|$SERVER_SHA|https://github.com/stremio-native/stream-server.git|stremio-native/stream-server"
)

verify_pins() {
  local rc=0 entry path name tag sha url slug head
  for entry in "${submodules[@]}"; do
    IFS='|' read -r path name tag sha url slug <<<"$entry"
    if [ ! -d "$ROOT/$path/.git" ] && [ ! -f "$ROOT/$path/.git" ]; then
      echo "  MISSING submodule checkout: $path (run: git submodule update --init --depth 1)" >&2
      rc=1; continue
    fi
    head="$(git -C "$ROOT/$path" rev-parse HEAD)"
    if [ "$head" != "$sha" ]; then
      echo "  MISMATCH $path: HEAD=$head expected=$sha ($tag)" >&2
      rc=1
    else
      echo "  OK $path @ $tag ($head)"
    fi
    # Check that the recorded submodule gitlink matches too, when present.
    if [ -d "$ROOT/.git" ] && git -C "$ROOT" ls-files --error-unmatch "$path" >/dev/null 2>&1; then
      local recorded
      recorded="$(git -C "$ROOT" ls-files -s "$path" | awk '{print $2}')"
      if [ -n "$recorded" ] && [ "$recorded" != "$sha" ]; then
        echo "  MISMATCH gitlink for $path: recorded=$recorded expected=$sha" >&2
        rc=1
      fi
    fi
  done
  return $rc
}

list_newer_tags() {
  local entry path name tag sha url slug
  for entry in "${submodules[@]}"; do
    IFS='|' read -r path name tag sha url slug <<<"$entry"
    echo "== $slug (pinned $tag)"
    git ls-remote --tags --sort=-v:refname "$url" 2>/dev/null \
      | grep -v '\^{}' | head -6 | awk '{print "   " $2 "  " $1}'
  done
  echo
  echo "NOTE: core tags use the 'stremio-core-web-vX.Y.Z' pattern; the newest tag is the pin."
}

changelog() {
  local entry path name tag sha url slug tmp
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' RETURN
  for entry in "${submodules[@]}"; do
    IFS='|' read -r path name tag sha url slug <<<"$entry"
    echo "== $slug: commits between $tag and upstream default branch"
    if git clone -q --depth 50 --filter=blob:none --no-checkout "$url" "$tmp/$name" 2>/dev/null; then
      git -C "$tmp/$name" log --oneline --no-decorate -20 "origin/HEAD" 2>/dev/null \
        | sed "s/^/   /" || echo "   (could not read remote HEAD log; shallow clone)"
      echo "   latest tags:"
      git -C "$tmp/$name" ls-remote --tags --sort=-v:refname origin 2>/dev/null \
        | grep -v '\^{}' | head -3 | sed "s/^/     /" || true
    else
      echo "   (clone failed; offline?)"
    fi
    echo
  done
}

check_patches() {
  # Patches in a series are cumulative (e.g. 0006 builds on the Cargo.toml block added by 0001),
  # so we replay them in order against a throwaway export of each submodule's pinned tree.
  # Nothing in the working tree or the submodule is modified.
  local rc=0 dir subj tmp n=0
  shopt -s nullglob
  for dir in "$ROOT"/patches/*/; do
    [ -d "$dir" ] || continue
    case "$(basename "$dir")" in
      stream-server) subj="$ROOT/vendor/stream-server" ;;
      stremio-core) subj="$ROOT/upstream/stremio-core" ;;
      stremio-web) subj="$ROOT/upstream/stremio-web" ;;
      *) echo "  SKIP unknown patch target: $(basename "$dir")"; continue ;;
    esac
    tmp="$(mktemp -d)"
    git -C "$subj" archive HEAD | tar -x -C "$tmp"
    git -C "$tmp" init -q
    for p in "$dir"*.patch; do
      if git -C "$tmp" apply --whitespace=nowarn "$p" 2>/tmp/sync-upstream-apply.err; then
        echo "  OK patch applies: ${p#$ROOT/}"
        n=$((n + 1))
      else
        echo "  FAIL patch does not apply: ${p#$ROOT/}" >&2
        sed 's/^/     /' /tmp/sync-upstream-apply.err >&2
        rc=1
      fi
    done
    rm -rf "$tmp"
  done
  shopt -u nullglob
  [ "$rc" = "0" ] || return 1
  [ "$n" -gt 0 ] || echo "  (no patches found)"
  return 0
}

update_pin() {
  local which="${1:-}" newtag="${2:-}"
  [ -n "$which" ] && [ -n "$newtag" ] || die "--update needs <core|web|server> <tag>"
  local entry path name tag sha url slug want_path=""
  for entry in "${submodules[@]}"; do
    IFS='|' read -r path name tag sha url slug <<<"$entry"
    if [ "$name" = "$which" ]; then want_path="$path"; break; fi
  done
  [ -n "$want_path" ] || die "unknown component: $which"
  local tmp newsha
  tmp="$(git ls-remote --tags "$url" "refs/tags/$newtag" "refs/tags/$newtag^{}" 2>/dev/null)"
  newsha="$(printf '%s\n' "$tmp" | awk '/\^\{\}$/ {print $1}')"
  [ -n "$newsha" ] || newsha="$(printf '%s\n' "$tmp" | head -1 | awk '{print $1}')"
  [ -n "$newsha" ] || fail "tag $newtag not found in $url (fetch tags first?)"
  echo "Retargeting $which -> $newtag ($newsha)"
  git -C "$ROOT/$want_path" fetch --depth 1 origin tag "$newtag"
  git -C "$ROOT/$want_path" checkout -q "$newtag"
  local var
  case "$which" in core) var=CORE;; web) var=WEB;; server) var=SERVER;; esac
  python3 - "$ROOT/pins.env" "${var}_TAG" "$newtag" "${var}_SHA" "$newsha" <<'PY'
import sys, pathlib
p = pathlib.Path(sys.argv[1]); tag_k, tag_v, sha_k, sha_v = sys.argv[2:6]
out = []
for line in p.read_text().splitlines():
    if line.startswith(tag_k + "="): line = f'{tag_k}="{tag_v}"'
    elif line.startswith(sha_k + "="): line = f'{sha_k}="{sha_v}"'
    out.append(line)
p.write_text("\n".join(out) + "\n")
PY
  echo "Updated pins.env. Remember to update docs/upstream-patches.md and git add the submodule + pins.env."
}

case "$cmd" in
  verify)
    echo "Verifying pinned upstream refs..."
    verify_pins
    echo "Newer upstream tags (informational):"
    list_newer_tags
    ;;
  --changelog|changelog) changelog ;;
  --check-patches|check-patches)
    echo "Dry-run patch series (git apply --check)..."
    check_patches
    echo "All patches apply cleanly."
    ;;
  --update|update) shift; update_pin "${1:-}" "${2:-}" ;;
  --all|all)
    echo "== verify"
    verify_pins
    echo "== patches"
    check_patches
    echo "== changelog"
    changelog
    ;;
  -h|--help)
    sed -n '2,14p' "$0" | sed 's/^# \{0,1\}//'
    ;;
  *) die "unknown option: $cmd (try --help)" ;;
esac
