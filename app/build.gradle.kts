import java.io.FileInputStream
import java.util.zip.ZipFile
import java.util.Properties

val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties()
if (keystorePropertiesFile.exists()) {
    keystoreProperties.load(FileInputStream(keystorePropertiesFile))
}
val androidKeystoreFile = System.getenv("ANDROID_KEYSTORE_FILE")?.takeIf { it.isNotBlank() }
val androidStorePassword = System.getenv("ANDROID_STORE_PASSWORD")?.takeIf { it.isNotBlank() }
val androidKeyAlias = System.getenv("ANDROID_KEY_ALIAS")?.takeIf { it.isNotBlank() }
val androidKeyPassword = System.getenv("ANDROID_KEY_PASSWORD")?.takeIf { it.isNotBlank() }
val androidSigningEnvironment = listOf(
    androidKeystoreFile,
    androidStorePassword,
    androidKeyAlias,
    androidKeyPassword
)
val hasAndroidSigningEnvironment = androidSigningEnvironment.any { it != null }
val completeAndroidSigningEnvironment = androidSigningEnvironment.all { it != null }
check(!hasAndroidSigningEnvironment || completeAndroidSigningEnvironment) {
    "Set all four ANDROID_* signing environment variables together."
}
val releaseSigningAvailable = keystorePropertiesFile.exists() || completeAndroidSigningEnvironment
val appVersionName = "0.9.0-alpha"
val nightlyBuildNumber = providers.gradleProperty("nightlyBuildNumber").orNull
// Nightly CI uses its run number. A hand-built release that must install over a
// nightly passes -PappVersionCode with a number at least as high.
val appVersionCode = (providers.gradleProperty("appVersionCode").orNull ?: nightlyBuildNumber)
    ?.let { requireNotNull(it.toIntOrNull()?.takeIf { code -> code > 0 }) { "Invalid version code: $it" } }
    ?: 6

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kotlin.serialization)
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

android {
    namespace = "com.whatsgo.app"
    compileSdk {
        // Compose 1.13 requires API 37.1 or later
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "com.whatsgo.app"
        minSdk = 24
        targetSdk = 37
        versionCode = appVersionCode
        versionName = nightlyBuildNumber?.let { "$appVersionName.nightly.$it" } ?: appVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // arm32 branch: Go engine is built for arm + arm64, so keep both ABIs
        // (armeabi-v7a for 32-bit phones, arm64-v8a for 64-bit phones).
        // CI passes -PtestAbi=x86_64 to run instrumented tests on an emulator.
        ndk {
            abiFilters += providers.gradleProperty("testAbi").getOrElse("arm64-v8a")
            abiFilters += "armeabi-v7a"
        }
    }
    buildFeatures {
        buildConfig = true
        compose = true
    }

    signingConfigs {
        create("release") {
            if (keystorePropertiesFile.exists()) {
                storeFile = file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            } else if (completeAndroidSigningEnvironment) {
                storeFile = file(requireNotNull(androidKeystoreFile))
                storePassword = requireNotNull(androidStorePassword)
                keyAlias = requireNotNull(androidKeyAlias)
                keyPassword = requireNotNull(androidKeyPassword)
            }
        }
    }

    sourceSets {
        getByName("androidTest") {
            assets.directories.add("$projectDir/schemas")
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            if (releaseSigningAvailable) {
                signingConfig = signingConfigs.getByName("release")
            }

            optimization {
                enable = true
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

val checkReleaseSigning = tasks.register("checkReleaseSigning") {
    val signingAvailable = releaseSigningAvailable
    doLast {
        check(signingAvailable) {
            "Release builds need a release key: add keystore.properties or set the four ANDROID_* signing variables."
        }
    }
}
tasks.configureEach {
    if (name == "preReleaseBuild") dependsOn(checkReleaseSigning)
}

// arm32 diagnostic: after the debug APK is built, fail loudly if any native
// library is missing its 32-bit (armeabi-v7a) copy — that crashes on launch.
// assembleDebug is created by the Android plugin during evaluation, so it
// can only be looked up once evaluation has finished.
afterEvaluate {
    tasks.named("assembleDebug") {
        doLast {
        // NOTE: project.file() resolves relative to the app module dir, so the
        // APK lives at build/outputs/... (NOT app/build/...).
        val apk = project.file("build/outputs/apk/debug/app-debug.apk")
        check(apk.exists()) { "Debug APK not found at $apk" }
        val zip = ZipFile(apk)
        val names = zip.entries().asSequence().map { it.name }.toList()
        zip.close()
        val arm = names.filter { it.startsWith("lib/armeabi-v7a/") }.map { it.substringAfterLast("/") }.toSet()
        val arm64 = names.filter { it.startsWith("lib/arm64-v8a/") }.map { it.substringAfterLast("/") }.toSet()
        logger.lifecycle("armeabi-v7a native libs: $arm")
        logger.lifecycle("arm64-v8a native libs: $arm64")
        check(arm.isNotEmpty()) { "No armeabi-v7a native libs in debug APK — 32-bit phones will crash on launch" }
        check(arm == arm64) { "Native libs differ between armeabi-v7a ($arm) and arm64-v8a ($arm64)" }
        }
    }
}

dependencies {
    implementation(libs.androidx.compose.runtime.annotation)
    implementation(files("libs/engine.aar"))
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.protobuf.javalite)
    ksp(libs.androidx.room.compiler)
    implementation(libs.zxing.core)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    implementation(libs.coil.gif)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media3.transformer)
    implementation(libs.androidx.media3.effect)
    implementation(libs.libphonenumber.android)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.video)
    implementation(libs.androidx.camera.view)
    testImplementation(libs.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.room.testing)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
