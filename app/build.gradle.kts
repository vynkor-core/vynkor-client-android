import com.android.build.api.artifact.SingleArtifact
import java.io.File
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    // Kotlin is built into AGP 9; kapt is AGP's legacy-kapt shim.
    alias(libs.plugins.legacy.kapt)
}

// where the app looks for its updates; only tests point it elsewhere
val updateUrl = providers.gradleProperty("updateUrl").orNull

android {
    namespace = "dev.vynkor.agent"
    // Android 17 (API 37): local-network permission, background-audio
    // hardening, widget bitmap cap — see docs/ANDROID_17.md.
    compileSdk = 37

    defaultConfig {
        // what the system and stores know the app by; the Kotlin namespace is separate
        applicationId = "win.vynkor.app"
        minSdk = 26
        targetSdk = 37
        versionCode = (findProperty("testVersionCode") as String?)?.toInt() ?: 5
        versionName = "0.1.4"
    }

    // R-26: per-ABI APKs (~1/3 the download); a universal APK is still built
    // so existing install scripts keep working.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = true
        }
    }

    signingConfigs {
        create("release") {
            // Credentials arrive from the environment/CI — never committed.
            // AGP signs with v2 alone at minSdk 26; vendor installers and file
            // scanners may still look for v1, and v3 allows changing the key later
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
            val ksPath = System.getenv("VYNKOR_RELEASE_STORE") ?: ""
            if (ksPath.isNotBlank()) {
                storeFile = file(ksPath)
                storePassword = System.getenv("VYNKOR_RELEASE_STORE_PASS")
                keyAlias = System.getenv("VYNKOR_RELEASE_KEY_ALIAS") ?: "vynkor"
                keyPassword = System.getenv("VYNKOR_RELEASE_KEY_PASS")
            }
        }
    }

    buildTypes {
        release {
            // R-21: R8 + resource shrinking. Keep rules live in
            // app/proguard-rules.pro (UniFFI/JNA).
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("release")
            buildConfigField("String", "UPDATE_URL", "\"${updateUrl ?: "https://dl.vynkor.win/android/latest.json"}\"")
        }
        debug {
            // a release cannot replace a debug build: another key; -PupdateUrl= to test updates
            buildConfigField("String", "UPDATE_URL", "\"${updateUrl.orEmpty()}\"")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
        // R-31: generated bindings instead of findViewById.
        viewBinding = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        // Robolectric's android-all for API 37 pokes FileDescriptor internals
        // through jdk.internal.access, closed by default on JDK 17+.
        unitTests.all {
            it.jvmArgs("--add-opens=java.base/jdk.internal.access=ALL-UNNAMED")
        }
    }

    packaging {
        jniLibs {
            // compressed: half the download, and the app updates itself from our server
            useLegacyPackaging = true
            // the voices are too slow on 32-bit phones (PhoneVoices.supported), and only the JNI library is used
            excludes += listOf("lib/armeabi-v7a/libonnxruntime.so", "lib/armeabi-v7a/libsherpa-onnx-*.so")
            excludes += listOf("**/libsherpa-onnx-c-api.so", "**/libsherpa-onnx-cxx-api.so")
        }
    }

    sourceSets {
        getByName("main") {
            // generated Kotlin bindings + jniLibs land here
            kotlin.srcDir("$projectDir/build/generated/uniffi/kotlin")
            jniLibs.srcDir("$projectDir/build/rustLibs")
            jniLibs.srcDir("$projectDir/build/speechLibs")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// Self-describing copies of the APKs in dist/:
// dist/vynkor-orb-v0.1.0-arm64-v8a-debug.apk. Uses the public variant API
// (the old applicationVariants/outputFileName hook is gone in AGP 9); the
// build outputs keep their default app-<abi>-<variant>.apk names, which is
// what scripts/install-device.sh looks for.
androidComponents {
    onVariants { variant ->
        val variantName = variant.name
        val cap = variantName.replaceFirstChar { it.uppercase() }
        val apkDir = variant.artifacts.get(SingleArtifact.APK)
        val loader = variant.artifacts.getBuiltArtifactsLoader()
        val distDir = rootProject.layout.projectDirectory.dir("dist")
        val copy = tasks.register("dist${cap}Apks") {
            inputs.files(apkDir)
            outputs.dir(distDir)
            doLast {
                val built = loader.load(apkDir.get()) ?: return@doLast
                built.elements.forEach { el ->
                    val src = File(el.outputFile)
                    val abi = src.name.removePrefix("app-").substringBeforeLast("-$variantName")
                    val name = "vynkor-orb-v${el.versionName ?: "0"}-$abi-$variantName.apk"
                    src.copyTo(distDir.file(name).asFile, overwrite = true)
                }
            }
        }
        tasks.matching { it.name == "assemble$cap" }.configureEach { finalizedBy(copy) }
    }
}

dependencies {
    // Voices that run on the phone (PhoneSpeaker.kt); scripts/fetch-voice-engine.sh downloads it.
    implementation(files("libs/sherpa-onnx-1.13.5.aar"))
    // UniFFI-generated Kotlin bindings use JNA to reach the Rust cdylib.
    // Use the AAR, not the JAR: the JAR's native libjnidispatch.so never
    // lands in the APK (libjnidispatch is packaged per-ABI in the AAR).
    implementation(libs.jna) { artifact { type = "aar" } }
    implementation(libs.markwon.core)
    // Rich AI-answer rendering: tables, strikethrough, auto-links and
    // prism4j syntax highlighting for fenced code blocks.
    implementation(libs.markwon.ext.tables)
    implementation(libs.markwon.ext.strikethrough)
    implementation(libs.markwon.linkify)
    // prism4j pulls legacy annotations-java5 which duplicates
    // org.jetbrains:annotations classes -> checkDebugDuplicateClasses.
    implementation(libs.markwon.syntax.highlight) {
        exclude(group = "org.jetbrains", module = "annotations-java5")
    }
    kapt(libs.prism4j.bundler)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.kotlinx.coroutines.android)
    // App-entry gate: BiometricPrompt (fingerprint) with PIN fallback.
    implementation(libs.androidx.biometric)
    // QR pairing: scan the host's `vynkor://pair` QR to fill a profile.
    implementation(libs.zxing.android.embedded)
    // R-30: JVM unit tests. Robolectric fakes the Android framework so
    // PairingPayload (Uri), HostProfile and ChatStore (org.json, prefs) are
    // testable without a device.
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
}

// Build the Rust core with cargo-ndk and copy the .so files next to the
// generated bindings. Declares inputs/outputs (R-26) so Gradle skips the
// multi-ABI release rebuild when rust/ sources are unchanged.
tasks.register<Exec>("cargoNdkBuild") {
    workingDir = File(rootProject.projectDir, "rust")
    val sdk = System.getenv("ANDROID_HOME") ?: "${System.getProperty("user.home")}/.android-sdk"
    environment("ANDROID_HOME", sdk)
    // audiopus_sys builds opus with CMake, whose Android platform module needs
    // the NDK named explicitly (cargo-ndk only configures the compilers).
    val ndk = System.getenv("ANDROID_NDK_ROOT")
        ?: File(sdk, "ndk").listFiles()?.filter { it.isDirectory }?.maxByOrNull { it.name }?.absolutePath
    if (ndk != null) environment("ANDROID_NDK_ROOT", ndk)
    val outDir = File(projectDir, "build/rustLibs")
    inputs.files(fileTree("$rootDir/rust/src"))
    inputs.file("$rootDir/rust/Cargo.toml")
    // linker flags (16 KB RELRO) live here; an edit must rebuild the .so
    inputs.file("$rootDir/rust/.cargo/config.toml")
    outputs.dir(outDir)
    doFirst {
        outDir.mkdirs()
    }
    commandLine(
        "cargo", "ndk",
        "-t", "arm64-v8a", "-t", "armeabi-v7a", "-t", "x86_64",
        "-o", outDir.absolutePath,
        "build", "--release",
    )
}

// The speech recognition library (speech/README.md), loaded through JNA like the core.
tasks.register<Exec>("cargoNdkBuildSpeech") {
    workingDir = File(rootProject.projectDir, "speech")
    val sdk = System.getenv("ANDROID_HOME") ?: "${System.getProperty("user.home")}/.android-sdk"
    environment("ANDROID_HOME", sdk)
    val outDir = File(projectDir, "build/speechLibs")
    inputs.files(fileTree("$rootDir/speech") { exclude("target") })
    outputs.dir(outDir)
    doFirst {
        outDir.mkdirs()
    }
    commandLine(
        "cargo", "ndk",
        "-t", "arm64-v8a", "-t", "armeabi-v7a", "-t", "x86_64",
        "-o", outDir.absolutePath,
        "build", "--release", "--locked",
    )
}

tasks.named("preBuild") {
    dependsOn("cargoNdkBuildSpeech")
}

tasks.named("preBuild") {
    dependsOn("cargoNdkBuild")
}

// Generate the Kotlin bindings from the compiled cdylib. Runs from the rust/
// crate dir so uniffi finds Cargo.toml + uniffi.toml.
tasks.register<Exec>("uniffiBindgen") {
    val soDir = File(projectDir, "build/rustLibs/arm64-v8a")
    val outDir = File(projectDir, "build/generated/uniffi/kotlin")
    workingDir = File(rootProject.projectDir, "rust")
    dependsOn("cargoNdkBuild")
    doFirst {
        outDir.mkdirs()
    }
    commandLine(
        "uniffi-bindgen", "generate",
        "--library", File(soDir, "libvynkor_agent_core.so").absolutePath,
        "--language", "kotlin",
        "--out-dir", outDir.absolutePath,
    )
}

tasks.named("preBuild") {
    dependsOn("uniffiBindgen")
}
