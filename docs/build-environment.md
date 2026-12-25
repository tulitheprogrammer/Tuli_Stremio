# Build Environment

Everything below was installed and exercised on macOS 26 (arm64) on 2026-12-26 while
producing the artifacts in `docs/verification.md`. No step requires a device except the
instrumented tests and `--adb` checks.

## Pinned toolchain

| Tool | Version | Notes |
|---|---|---|
| JDK | 21 (Homebrew `openjdk@21`) | system default is JDK 11; set `JAVA_HOME` explicitly |
| Gradle | 9.5.1 (wrapper) | `android/gradle/wrapper/gradle-wrapper.properties` |
| Android Gradle Plugin | 9.2.0 | built-in Kotlin support (do NOT add `org.jetbrains.kotlin.android`; AGP 9 rejects it) |
| Android SDK | platform 37 (`platforms;android-37.0`), build-tools 37.0.0, platform-tools | `android/gradle.properties` |
| Android NDK | 29.0.13846066 | matches `pins.env` |
| Rust | stable 1.97.1 | `cargo-ndk` 4.1.2, `wasm-pack` 0.15.2 |
| Rust targets | `aarch64-linux-android`, `x86_64-linux-android`, `armv7-linux-androideabi`, `wasm32-unknown-unknown` | |
| Node / pnpm | Node 22.20.0 / pnpm 11.8.0 (corepack) | stremio-web needs Node >= 22 |
| GNU sed | Homebrew `gnu-sed` | required on macOS by `stremio-core-web/scripts/build.sh` (`sed -i` without suffix) |

## One-time install (macOS, Homebrew)

```bash
brew install openjdk@21 gnu-sed
corepack enable && corepack prepare pnpm@11.8.0 --activate

# Rust extras
cargo install cargo-ndk --locked
cargo install wasm-pack --locked
rustup target add aarch64-linux-android x86_64-linux-android armv7-linux-androideabi wasm32-unknown-unknown

# Android SDK (any location works; export ANDROID_HOME)
SDK="$HOME/.local/share/tuli-android-sdk"
mkdir -p "$SDK/cmdline-tools" && cd "$SDK/cmdline-tools"
curl -sSL -o cmdtools.zip https://dl.google.com/android/repository/commandlinetools-mac-13114758_latest.zip
unzip -q cmdtools.zip && mv cmdline-tools latest
export ANDROID_HOME="$SDK" PATH="$SDK/cmdline-tools/latest/bin:$PATH"
yes | sdkmanager --licenses
sdkmanager "platform-tools" "platforms;android-37.0" "build-tools;37.0.0" "ndk;29.0.13846066"
# optional, for on-device checks:
sdkmanager "emulator" "system-images;android-35;default;arm64-v8a"
```

## Environment used by the scripts

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
export ANDROID_HOME=$HOME/.local/share/tuli-android-sdk
export ANDROID_NDK_HOME=$ANDROID_HOME/ndk/29.0.13846066
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$HOME/.cargo/bin:$PATH"
```

## Release signing

`android/app/build.gradle.kts` uses **no signing config by default** → `assembleRelease` emits
`*-release-unsigned.apk`, which `scripts/verify-apk.sh` rejects. Provide all four of
`TULI_KEYSTORE_FILE`, `TULI_KEYSTORE_PASSWORD`, `TULI_KEY_ALIAS`, `TULI_KEY_PASSWORD` (Gradle
`-P` properties or environment) to get signed release APKs. The test keystore under
`android/keystore/` used for local verification is gitignored and must not be used for
distribution.

## Emulator used for Phase 4 verification

```bash
avdmanager create avd -n tuli_test -k "system-images;android-35;default;arm64-v8a" -d pixel_6
emulator -avd tuli_test -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect -memory 3072 &
adb wait-for-device
```
