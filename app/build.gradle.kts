plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// ---------------------------------------------------------------------------
// Versioning
// ---------------------------------------------------------------------------
// versionName is fixed at 1.0 — do not derive it. Only versionCode moves: it is
// the number of commits reachable from HEAD, so every commit produces an
// installable upgrade with no manual edit.
//
// versionCode priority:
//   -PversionCode=123        (Gradle property)
//   VERSION_CODE=123         (environment variable)
//   git rev-list --count HEAD (default)
//   1                        (no git checkout, e.g. a source tarball)
fun gitCommitCount(): Int? = runCatching {
    providers.exec {
        commandLine("git", "rev-list", "--count", "HEAD")
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim().toIntOrNull()
}.getOrNull()

val buildNumber: Int =
    providers.gradleProperty("versionCode").orNull?.toIntOrNull()
        ?: providers.environmentVariable("VERSION_CODE").orNull?.toIntOrNull()
        ?: gitCommitCount()
        ?: 1

// Fixed on purpose: the app is versioned by commit count, not by this string.
val appVersionName = "1.0"

android {
    namespace = "dev.shiko.batterymonitor"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "dev.shiko.batterymonitor"
        minSdk = 29
        targetSdk = 37
        // Commit count: monotonic, so `adb install -r` always accepts the new APK.
        versionCode = buildNumber
        versionName = appVersionName

        // Single ABI: the app ships for 64-bit ARM devices only.
        ndk {
            abiFilters += "arm64-v8a"
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            // Signed with the debug key on purpose: the release build is for
            // sideloading (R8-optimised), not for Play distribution.
            signingConfig = signingConfigs.getByName("debug")
            // `packageScope` defaults to "**" (opt everything); narrowing it keeps every other
            // package untouched and costs ~6 MB of dex, so we deliberately leave it at the default.
            optimization {
                enable = true
            }
        }
    }

    androidResources {
        // Only the languages the UI actually ships: AndroidX otherwise contributes ~80 locales.
        localeFilters += listOf("zh", "zh-rTW", "ja")
    }

    packaging {
        resources {
            // Build metadata and licence files are not needed at runtime.
            excludes += setOf(
                "META-INF/*.version",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/DEPENDENCIES",
                "META-INF/**/LICENSE*",
                "META-INF/version-control-info.textproto",
                "DebugProbesKt.bin",
                // Kotlin builtin reflection metadata: the app does not reflect on builtin types.
                "kotlin/**/*.kotlin_builtins",
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        compose = true
    }
}

// Lets CI (and you) read the derived version without building:
//   ./gradlew -q :app:printVersion
tasks.register("printVersion") {
    group = "help"
    description = "Prints the derived versionCode/versionName."
    val code = buildNumber
    val name = appVersionName
    doLast {
        println("versionCode=$code")
        println("versionName=$name")
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.foundation)
    debugImplementation(libs.androidx.ui.tooling.preview)

    implementation(libs.miuix)
    implementation(libs.miuix.icons)
    // Backdrop blur for the collapsing top app bar.
    implementation(libs.miuix.blur)

    // Shizuku: lets the app run shell commands (dumpsys batterystats / battery) with the shell uid
    // so per-app power figures come from the system's own accounting instead of being estimated.
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}

// A detached executable, not a JNI library. Ship it as an asset for the root bridge.
abstract class CompileSampler : Exec() {
    @get:OutputDirectory abstract val assetsDir: DirectoryProperty
}
val sdkRoot = androidComponents.sdkComponents.sdkDirectory
val compileSampler = tasks.register<CompileSampler>("compileSampler") {
    val ndk = providers.environmentVariable("ANDROID_NDK_HOME").orNull
        ?: sdkRoot.get().dir("ndk/27.3.13750724").asFile.absolutePath
    val host = System.getProperty("os.name")
    val platform = when {
        host.startsWith("Windows") -> "windows-x86_64"
        host.startsWith("Mac") -> "darwin-x86_64"
        else -> "linux-x86_64"
    }
    val exe = if (host.startsWith("Windows")) ".exe" else ""
    val compiler = file("$ndk/toolchains/llvm/prebuilt/$platform/bin/clang++$exe")
    val source = file("src/main/cpp/sampler.cpp")
    assetsDir.set(layout.buildDirectory.dir("generated/samplerAssets"))
    val output = assetsDir.get().file("bm-sampler").asFile
    inputs.files(source, compiler)
    commandLine(compiler, "--target=aarch64-linux-android29", "-std=c++17", "-nostdlib++",
        "-Oz", "-Wall", "-Werror", "-fPIE", "-pie", "-Wl,-z,max-page-size=16384",
        "-Wl,-s", source, "-o", output)
}
android.sourceSets.getByName("main").assets.directories.add(layout.buildDirectory.dir("generated/samplerAssets").get().asFile.path)
tasks.named("preBuild").configure { dependsOn(compileSampler) }
