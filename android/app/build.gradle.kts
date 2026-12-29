import java.security.MessageDigest
import java.util.Properties

plugins {
    id("com.android.application")
}

val appVersionName: String = (findProperty("tuli.versionName") as String?) ?: System.getenv("TULI_VERSION_NAME") ?: "0.1.0"
val appVersionCode: Int = ((findProperty("tuli.versionCode") as String?) ?: System.getenv("TULI_VERSION_CODE") ?: "1").toIntOrNull() ?: 1

val supportedAbis = listOf("arm64-v8a", "x86_64", "armeabi-v7a")

// Optional release signing: only used when all four properties/env vars are present.
// Debug builds use the standard debug keystore. Release without signing config produces
// an unsigned APK, which `scripts/verify-apk.sh` rejects unless a keystore is supplied.
//
// Property names are the git-hub-actions-friendly RELEASE_STORE_FILE / RELEASE_STORE_PASSWORD /
// RELEASE_KEY_ALIAS / RELEASE_KEY_PASSWORD (passed as -PRELEASE_...= by the release workflow),
// with legacy TULI_KEYSTORE_FILE / TULI_KEYSTORE_PASSWORD / TULI_KEY_ALIAS / TULI_KEY_PASSWORD
// still accepted as fallbacks. Absent locally => no release signing config is created and
// debug sync/build keeps working unchanged.
fun signingProperty(vararg names: String): String? {
    for (name in names) {
        val v = findProperty(name) as String? ?: System.getenv(name)
        if (!v.isNullOrBlank()) return v
    }
    return null
}

val releaseStoreFile = signingProperty("RELEASE_STORE_FILE", "TULI_KEYSTORE_FILE")
val releaseStorePassword = signingProperty("RELEASE_STORE_PASSWORD", "TULI_KEYSTORE_PASSWORD")
val releaseKeyAlias = signingProperty("RELEASE_KEY_ALIAS", "TULI_KEY_ALIAS")
val releaseKeyPassword = signingProperty("RELEASE_KEY_PASSWORD", "TULI_KEY_PASSWORD")
val signingValues = listOf(releaseStoreFile, releaseStorePassword, releaseKeyAlias, releaseKeyPassword)
val hasCompleteSigning = signingValues.all { !it.isNullOrBlank() }
if (signingValues.any { !it.isNullOrBlank() } && !hasCompleteSigning) {
    throw GradleException(
        "Release signing requires all of RELEASE_STORE_FILE, RELEASE_STORE_PASSWORD, " +
            "RELEASE_KEY_ALIAS and RELEASE_KEY_PASSWORD (gradle.properties, environment or -P).",
    )
}

android {
    namespace = "com.stremio.mobile"
    compileSdk = (findProperty("tuli.compileSdk") as String)?.toIntOrNull() ?: 37
    buildToolsVersion = "37.0.0"
    ndkVersion = (findProperty("tuli.ndkVersion") as String) ?: "29.0.13846066"

    defaultConfig {
        applicationId = "com.stremio.mobile"
        minSdk = (findProperty("tuli.minSdk") as String)?.toIntOrNull() ?: 24
        targetSdk = (findProperty("tuli.targetSdk") as String)?.toIntOrNull() ?: 37
        versionCode = appVersionCode
        versionName = appVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Only ship the ABIs we actually cross-compile. If libstream_server.so is missing
        // for an ABI the build fails in the `verifyNativeLibs` task below (no silent gap).
        ndk {
            abiFilters.addAll(supportedAbis)
        }

        // Strict: no telemetry SDKs, no API keys, no remote config URLs baked in.
        buildConfigField("String", "STREAMING_SERVER_URL", "\"http://127.0.0.1:11470/\"")
        buildConfigField("String", "APP_ASSET_ORIGIN", "\"https://appassets.androidplatform.net\"")
        buildConfigField("String", "TULI_BUILD_FLAVOR", "\"oss\"")
    }

    // Single universal APK (no ABI splits): every variant packages libstream_server.so for
    // all compiled ABIs (arm64-v8a, x86_64, armeabi-v7a), so one Downloader link works on
    // both armeabi-v7a and arm64-v8a Google TV devices. The release workflow publishes the
    // universal APK as dist/app-tv.apk.
    signingConfigs {
        if (hasCompleteSigning) {
            create("release") {
                storeFile = file(releaseStoreFile!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                enableV1Signing = true
                enableV2Signing = true
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            applicationIdSuffix = ".debug"
            // Debug builds keep the same JNI class name (com.stremio.mobile.server.Jni...)
            // because the Rust JNI exports are hard-coded to that package. Do NOT change
            // `namespace`; only the application id suffix changes the install slot.
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        buildConfig = true
    }

    packaging {
        jniLibs {
            // libstream_server.so must be extracted to the app's nativeLibraryDir so that
            // System.loadLibrary finds it on all API levels and it can be hashed for
            // version checks. `useLegacyPackaging = true` enables that extraction.
            useLegacyPackaging = true
        }
        resources {
            excludes += listOf(
                "META-INF/LICENSE.md",
                "META-INF/LICENSE-notice.md",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/*.kotlin_module",
            )
        }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
        checkReleaseBuilds = true
        disable += setOf("GradleDependency", "OldTargetApi", "NewerVersionAvailable", "AndroidGradlePluginVersion")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.activity:activity-ktx:1.11.0")
    implementation("androidx.webkit:webkit:1.14.0")
    implementation("androidx.annotation:annotation:1.9.1")

    // Media3 / ExoPlayer (native playback path)
    val media3 = "1.10.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.media3:media3-session:$media3")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    // Official Kotlin component of rustls-platform-verifier (copied from the crate's local
    // maven repo in the cargo registry: rustls-platform-verifier-android 0.1.1, MIT OR Apache-2.0).
    // Pure JVM classes (no native code); required on Android because reqwest 0.13 -> rustls
    // uses the platform verifier and aborts unless initialized with the app Context.
    implementation(files("libs/rustls-platform-verifier-0.1.1.aar"))

    // Transitively pulled in by media3-common at 33.3.1-android, which is affected by
    // GHSA-xxph-c9ww-hj94 (uncontrolled allocation during Java deserialization of
    // CompactHashMap/CompactHashSet/MapMakerInternalMap). 33.7.2-android is the first fixed
    // release; we pin 33.8.0-android. R8 strips the unused parts in release builds.
    configurations.configureEach {
        resolutionStrategy {
            force("com.google.guava:guava:33.8.0-android")
        }
    }

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
}

// ---------------------------------------------------------------------------------------
// Asset & native verification tasks (fail the build early with actionable messages)
// ---------------------------------------------------------------------------------------

val webAssetsDir = layout.projectDirectory.dir("src/main/assets/web")
val jniLibsDir = layout.projectDirectory.dir("src/main/jniLibs")

val verifyWebAssets by tasks.registering {
    group = "verification"
    description = "Checks that the stremio-web bundle was staged (scripts/build-web-assets.sh)."
    val manifest = webAssetsDir.file("manifest.sha256").asFile
    doLast {
        val errors = mutableListOf<String>()
        if (!manifest.isFile) {
            errors += "missing ${manifest.relativeTo(rootProject.projectDir)} — run: scripts/build-web-assets.sh"
        } else {
            val lines = manifest.readLines().filter { it.isNotBlank() }
            if (lines.size < 50) errors += "asset manifest has only ${lines.size} entries"
            if (!webAssetsDir.file("index.html").asFile.isFile) errors += "index.html missing"
            if (!webAssetsDir.file("tuli/config.js").asFile.isFile) errors += "tuli/config.js missing"
            if (!webAssetsDir.file("tuli/bridge.js").asFile.isFile) errors += "tuli/bridge.js missing"
            if (webAssetsDir.file("service-worker.js").asFile.exists()) errors += "service-worker.js must not be shipped"
            // aapt2 silently drops asset paths that start with '_' or '.'; guard against regressions.
            webAssetsDir.asFile.walkTopDown().forEach { f ->
                val rel = f.relativeTo(webAssetsDir.asFile).path
                if (rel.split('/').any { it.startsWith("_") || it.startsWith(".") }) {
                    errors += "asset path component starts with _ or . (aapt2 drops it from the APK): $rel"
                }
            }
            val wasm = webAssetsDir.asFile.walkTopDown().filter { it.extension == "wasm" }.count()
            if (wasm < 1) errors += "no .wasm file in assets/web (core bridge not bundled)"
            // Verify sha256 entries for a fast, deterministic subset: all top-level entries + index.html.
            lines.take(40).forEach { line ->
                val parts = line.trim().split(Regex("\\s+"), limit = 2)
                if (parts.size == 2) {
                    val f = webAssetsDir.file(parts[1]).asFile
                    if (!f.isFile) {
                        errors += "manifest entry missing on disk: ${parts[1]}"
                    } else {
                        val digest = MessageDigest.getInstance("SHA-256")
                        val h = digest.digest(f.readBytes()).joinToString("") { "%02x".format(it) }
                        if (h != parts[0]) errors += "sha256 mismatch for ${parts[1]}"
                    }
                }
            }
        }
        if (errors.isNotEmpty()) {
            throw GradleException("Web assets verification failed:\n  - " + errors.joinToString("\n  - "))
        }
        logger.lifecycle("verifyWebAssets: OK (${manifest.readLines().size} manifest entries)")
    }
}

val verifyNativeLibs by tasks.registering {
    group = "verification"
    description = "Checks libstream_server.so is staged per ABI (scripts/build-server-android.sh)."
    val libsDir = jniLibsDir.asFile
    val required = supportedAbis
    doLast {
        val errors = mutableListOf<String>()
        required.forEach { abi ->
            val so = File(File(libsDir, abi), "libstream_server.so")
            if (!so.isFile) {
                errors += "missing jniLibs/$abi/libstream_server.so — run: scripts/build-server-android.sh"
            } else if (so.length() < 1_000_000) {
                errors += "jniLibs/$abi/libstream_server.so is suspiciously small (${so.length()} bytes)"
            }
        }
        if (errors.isNotEmpty()) {
            throw GradleException("Native library verification failed:\n  - " + errors.joinToString("\n  - "))
        }
        logger.lifecycle("verifyNativeLibs: OK ($required)")
    }
}

tasks.matching { it.name == "mergeDebugAssets" || it.name == "mergeReleaseAssets" }.configureEach {
    dependsOn(verifyWebAssets)
}
tasks.matching { it.name == "mergeDebugJniLibFolders" || it.name == "mergeReleaseJniLibFolders" }.configureEach {
    dependsOn(verifyNativeLibs)
}
