#!/usr/bin/env bash
# build-server-android.sh — cross-compile vendor/stream-server's libstream_server.so
# for Android using cargo-ndk, and stage it into android/app/src/main/jniLibs/<abi>/.
#
# Default backend is --features librqbit --no-default-features (pure Rust, no vcpkg).
# The upstream 'libtorrent' feature needs vcpkg (libtorrent + OpenSSL for Android) and is
# opt-in via BACKEND=libtorrent with VCPKG_ROOT / VCPKG_INSTALLED_DIR / VCPKGRS_TRIPLET set.
#
# Usage:
#   scripts/build-server-android.sh                 # arm64-v8a (primary) + x86_64 (emulator)
#   scripts/build-server-android.sh --abi arm64-v8a # single ABI
#   scripts/build-server-android.sh --all-abis      # + armeabi-v7a (only if it builds cleanly)
#   scripts/build-server-android.sh --clean
#
# Environment:
#   ANDROID_NDK_HOME  (required) e.g. ~/.local/share/tuli-android-sdk/ndk/29.0.13846066
#   BACKEND           librqbit (default) | libtorrent
#   PLATFORM          Android API level for the NDK sysroot (default: 24 = minSdk)
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source=../pins.env
source "$ROOT/pins.env"

SERVER_DIR="$ROOT/vendor/stream-server"
SERVER_CRATE="$SERVER_DIR/server"
JNI_OUT="$ROOT/android/app/src/main/jniLibs"
PATCH_DIR="$ROOT/patches/stream-server"
PLATFORM="${PLATFORM:-$MIN_SDK}"
BACKEND="${BACKEND:-librqbit}"

ABIS=()
CLEAN=0
while [ $# -gt 0 ]; do
  case "$1" in
    --abi) shift; ABIS+=("${1:-}") ;;
    --all-abis) ABIS+=(arm64-v8a x86_64 armeabi-v7a) ;;
    --clean) CLEAN=1 ;;
    -h|--help) sed -n '2,22p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "build-server-android: unknown argument: $1" >&2; exit 2 ;;
  esac
  shift
done
[ ${#ABIS[@]} -gt 0 ] || ABIS=(arm64-v8a x86_64)

die()  { echo "build-server-android: ERROR: $*" >&2; exit 1; }
note() { echo "==> $*"; }

command -v cargo >/dev/null 2>&1 || die "cargo not found (install Rust via rustup)"
cargo ndk --version >/dev/null 2>&1 || die "cargo-ndk not found (cargo install cargo-ndk --locked)"

if [ -z "${ANDROID_NDK_HOME:-}" ] || [ ! -d "${ANDROID_NDK_HOME:-}" ]; then
  for cand in "$HOME/Library/Android/sdk/ndk/$NDK_VERSION" "$HOME/.local/share/tuli-android-sdk/ndk/$NDK_VERSION" "${ANDROID_HOME:-}/ndk/$NDK_VERSION"; do
    if [ -d "$cand" ]; then ANDROID_NDK_HOME="$cand"; break; fi
  done
fi
[ -n "${ANDROID_NDK_HOME:-}" ] && [ -d "$ANDROID_NDK_HOME" ] \
  || die "ANDROID_NDK_HOME not set and no NDK $NDK_VERSION found (install: sdkmanager 'ndk;$NDK_VERSION')"
export ANDROID_NDK_HOME
note "NDK: $ANDROID_NDK_HOME"

abi_to_target() {
  case "$1" in
    arm64-v8a)   echo "aarch64-linux-android" ;;
    x86_64)      echo "x86_64-linux-android" ;;
    armeabi-v7a) echo "armv7-linux-androideabi" ;;
    x86)         echo "i686-linux-android" ;;
    *) die "unsupported ABI: $1" ;;
  esac
}

for abi in "${ABIS[@]}"; do
  rust_target="$(abi_to_target "$abi")"
  rustup target list --installed 2>/dev/null | grep -qx "$rust_target" \
    || die "Rust target $rust_target not installed (run: rustup target add $rust_target)"
done

# --- Apply the isolated Android patch series temporarily ---------------------------------
shopt -s nullglob
PATCHES=("$PATCH_DIR"/*.patch)
shopt -u nullglob
[ ${#PATCHES[@]} -gt 0 ] || die "no patches found in $PATCH_DIR"
git -C "$SERVER_DIR" diff --quiet \
  || die "vendor/stream-server has local modifications; refusing to apply patches (run: git -C vendor/stream-server checkout -- .)"
restore_patch() {
  git -C "$SERVER_DIR" checkout -- . 2>/dev/null || true
}
trap restore_patch EXIT
for p in "${PATCHES[@]}"; do
  git -C "$SERVER_DIR" apply --whitespace=nowarn "$p" || die "patch does not apply: $(basename "$p")"
  note "Applied $(basename "$p") (restored on exit)"
done

# --- Feature flags -----------------------------------------------------------------------
FEATURE_ARGS=()
if [ "$BACKEND" = "librqbit" ]; then
  FEATURE_ARGS=(--no-default-features --features librqbit)
elif [ "$BACKEND" = "libtorrent" ]; then
  FEATURE_ARGS=(--no-default-features --features libtorrent)
  [ -n "${VCPKG_ROOT:-}" ] || die "BACKEND=libtorrent requires VCPKG_ROOT and an Android libtorrent+openssl install (see docs/phase-0-audit.md)"
  [ -n "${VCPKG_INSTALLED_DIR:-}" ] || die "BACKEND=libtorrent requires VCPKG_INSTALLED_DIR"
  [ -n "${VCPKGRS_TRIPLET:-}" ] || die "BACKEND=libtorrent requires VCPKGRS_TRIPLET"
  export OPENSSL_DIR="$VCPKG_INSTALLED_DIR/$VCPKGRS_TRIPLET"
  export PKG_CONFIG_ALLOW_CROSS=1
  export PKG_CONFIG_PATH="$OPENSSL_DIR/lib/pkgconfig"
  export PKG_CONFIG_SYSROOT_DIR="$OPENSSL_DIR"
else
  die "unknown BACKEND=$BACKEND (use librqbit or libtorrent)"
fi

# shellcheck disable=SC1091
[ -f "$HOME/.cargo/env" ] && source "$HOME/.cargo/env"

if [ "$CLEAN" = "1" ]; then
  note "cargo clean -p server"
  (cd "$SERVER_CRATE" && cargo clean -p server --target-dir "$SERVER_DIR/target" --release)
fi

for abi in "${ABIS[@]}"; do
  rust_target="$(abi_to_target "$abi")"
  note "Building server for $abi ($rust_target, platform $PLATFORM, backend $BACKEND)"
  if ! (cd "$SERVER_CRATE" && cargo ndk --target "$rust_target" --platform "$PLATFORM" \
          build --release "${FEATURE_ARGS[@]}" 2>&1 | tee "$ROOT/.build-server-$abi.log" | tail -n 25); then
    echo "build-server-android: cargo ndk build FAILED for $abi. Last errors:" >&2
    grep -nE "^error|error\[|undefined symbol|cannot find|fatal error|is not available for" "$ROOT/.build-server-$abi.log" | tail -n 20 >&2 || tail -n 30 "$ROOT/.build-server-$abi.log" >&2
    exit 1
  fi
  [ "${PIPESTATUS[0]}" -eq 0 ] || exit 1

  so="$SERVER_DIR/target/$rust_target/release/libstream_server.so"
  [ -f "$so" ] || die "expected output missing: $so"
  mkdir -p "$JNI_OUT/$abi"
  cp -f "$so" "$JNI_OUT/$abi/libstream_server.so"

  # The C++ runtime: when libstream_server.so has NEEDED libc++_shared.so (C++ code from the
  # vendored openssl-src build or other build scripts), package the NDK's shared STL next to
  # it for this ABI. After the 0007 advisory upgrades the armeabi-v7a build no longer links it,
  # so stage it only when the ELF actually needs it and remove any stale copy otherwise.
  case "$abi" in
    arm64-v8a) ndk_triple="aarch64-linux-android" ;;
    x86_64) ndk_triple="x86_64-linux-android" ;;
    armeabi-v7a) ndk_triple="arm-linux-androideabi" ;;
    *) die "no libc++_shared.so mapping for ABI $abi" ;;
  esac
  NEEDED_READELF="$(find "$ANDROID_NDK_HOME" -name llvm-readelf \( -type f -o -type l \) 2>/dev/null | head -1 || true)"
  if [ -n "$NEEDED_READELF" ] && "$NEEDED_READELF" -d "$so" | grep -Fq "libc++_shared.so"; then
    cxx_shared="$(find "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" -path "*/sysroot/usr/lib/$ndk_triple/libc++_shared.so" -type f 2>/dev/null | head -1)"
    [ -n "$cxx_shared" ] || die "libc++_shared.so not found in NDK sysroot for $ndk_triple"
    cp -f "$cxx_shared" "$JNI_OUT/$abi/libc++_shared.so"
    note "Staged $abi: $(ls -lh "$JNI_OUT/$abi/libstream_server.so" | awk '{print $5}') libstream_server.so + libc++_shared.so"
  else
    rm -f "$JNI_OUT/$abi/libc++_shared.so"
    note "Staged $abi: $(ls -lh "$JNI_OUT/$abi/libstream_server.so" | awk '{print $5}') libstream_server.so (no libc++_shared.so needed)"
  fi
done

# --- Verify staging (ELF ABI, stripping, JNI symbols) ------------------------------------
note "Verifying staged shared libraries"
NDK_READELF="$(find "$ANDROID_NDK_HOME" -name llvm-readelf \( -type f -o -type l \) 2>/dev/null | head -1 || true)"
NDK_STRIP="$(find "$ANDROID_NDK_HOME" -name llvm-strip \( -type f -o -type l \) 2>/dev/null | head -1 || true)"
[ -n "$NDK_READELF" ] || die "llvm-readelf not found under $ANDROID_NDK_HOME"
for abi in "${ABIS[@]}"; do
  f="$JNI_OUT/$abi/libstream_server.so"
  # awk (not grep -m1) to consume the full stream: with `set -o pipefail`, grep exiting early
  # can SIGPIPE llvm-readelf and abort the script.
  machine="$("$NDK_READELF" -h "$f" | awk '/Machine:/{print; exit}')"
  want="AArch64"; [ "$abi" = "x86_64" ] && want="X86-64"; [ "$abi" = "armeabi-v7a" ] && want="ARM"
  case "$machine" in
    *"$want"*) arch="$want" ;;
    *) die "$abi: ELF machine line is '$machine', expected $want" ;;
  esac
  syms="$("$NDK_READELF" --dyn-syms -W "$f" | awk '/Java_com_stremio_mobile_server_JniStreamingServerController_/{n++} END{print n+0}')"
  [ "$syms" -ge 3 ] || die "$abi: expected >=3 JNI entry points, found $syms"
  has_symtab="$("$NDK_READELF" -S "$f" | awk '/\.symtab/{n++} END{print n+0}')"
  needed="$("$NDK_READELF" -d "$f" | awk '/NEEDED/{print $NF}' | tr '\n' ' ')"
  for dep in libdl.so libm.so libc.so; do
    case "$needed" in *"[$dep]"*) ;; *) die "$abi: expected NEEDED $dep, got: $needed" ;; esac
  done
  # libc++_shared.so is allowed and required exactly when the ELF links it.
  has_cxx_need=0
  case "$needed" in *"libc++_shared.so"*) has_cxx_need=1 ;; esac
  if [ "$has_cxx_need" = "1" ]; then
    [ -f "$JNI_OUT/$abi/libc++_shared.so" ] || die "$abi: ELF needs libc++_shared.so but it was not staged"
  else
    [ -f "$JNI_OUT/$abi/libc++_shared.so" ] && die "$abi: stray libc++_shared.so staged but ELF does not need it"
  fi
  for bad in libtorrent-rasterbar.so libssl.so libcrypto.so; do
    case "$needed" in *"[$bad]"*) die "$abi: unexpected shared dependency $bad" ;; esac
  done
  echo "  OK $abi: ELF=$arch jni_symbols=$syms symtab_present=$has_symtab libc++_shared=$( [ "$has_cxx_need" = "1" ] && echo staged || echo not-needed ) size=$(stat -f%z "$f" 2>/dev/null || stat -c%s "$f")"
  if [ "$has_symtab" != "0" ] && [ -n "$NDK_STRIP" ]; then
    echo "  WARN $abi: debug symbols present despite strip=true in profile (check Cargo.toml profile)"
  fi
done

note "Done. jniLibs staged under $JNI_OUT"
