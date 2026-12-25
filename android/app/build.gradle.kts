plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The web UI (../www) + version.json are bundled into the APK as the offline fallback.
val wwwOut = layout.buildDirectory.dir("generated/wwwAssets")
val syncWww by tasks.registering(Copy::class) {
    from(rootProject.file("../www")) { into("www") }
    from(rootProject.file("../version.json")) { into("www") }
    into(wwwOut)
    doFirst {
        check(rootProject.file("../www/index.html").exists()) { "www/index.html not found at ${rootProject.file("../www")}" }
    }
}
// Always run before any build step so the assets dir exists when AGP merges assets.
tasks.named("preBuild") { dependsOn(syncWww) }

android {
    namespace = "com.ixrrohitt.fived"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.ixrrohitt.fived"
        minSdk = 24            // Android 7.0+ (every library we use supports 24)
        targetSdk = 34
        // versionCode comes from "apk_version" in ../version.json: bump it whenever you push a new APK,
        // otherwise some phones refuse to install it over the old one ("package appears to be invalid").
        val apkVer = Regex("\"apk_version\"\\s*:\\s*(\\d+)").find(rootProject.file("../version.json").readText())?.groupValues?.get(1)?.toInt() ?: 1
        versionCode = apkVer
        versionName = "1.$apkVer"
    }

    // One universal APK (every CPU type: arm64, armv7, x86_64, x86) + a smaller arm64-only APK for modern phones.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
            isUniversalApk = true
        }
    }
    lint { abortOnError = false; checkReleaseBuilds = false }   // never let a lint warning block the APK

    // Fixed key (committed) so every build can be installed over the previous one.
    signingConfigs {
        create("fived") {
            storeFile = rootProject.file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
            // sign with ALL schemes: Android 10+ only needs v2, but some custom ROMs / GSIs / third-party installers
            // still report "package appears to be invalid" for APKs that carry only the v2 block
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("fived")
        }
        debug { signingConfig = signingConfigs.getByName("fived") }
    }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { jniLibs { useLegacyPackaging = true } }   // yt-dlp / python / ffmpeg are shipped as native libs
    sourceSets.getByName("main").assets.srcDir(wwwOut)
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")
    implementation("com.github.teamnewpipe:NewPipeExtractor:v0.27.1")
    implementation("io.github.junkfood02.youtubedl-android:library:0.17.2")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.17.2")
    implementation("io.github.junkfood02.youtubedl-android:aria2c:0.17.2")   // multi-connection downloads
    implementation("androidx.webkit:webkit:1.11.0")
}
