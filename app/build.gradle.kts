import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Release signing credentials are read from (in order):
//   1. keystore.properties at the repo root (gitignored, for local releases)
//   2. env vars SCREENCAST_KEYSTORE_FILE / _PASSWORD / _KEY_ALIAS / _KEY_PASSWORD (for CI)
// If none are present, assembleRelease still produces an unsigned APK (not installable).
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) keystorePropsFile.inputStream().use { load(it) }
}
fun signingValue(key: String, env: String): String? =
    keystoreProps.getProperty(key) ?: System.getenv(env)

val releaseKeystore = signingValue("storeFile", "SCREENCAST_KEYSTORE_FILE")
val releaseStorePassword = signingValue("storePassword", "SCREENCAST_KEYSTORE_PASSWORD")
val releaseKeyAlias = signingValue("keyAlias", "SCREENCAST_KEY_ALIAS")
val releaseKeyPassword = signingValue("keyPassword", "SCREENCAST_KEY_PASSWORD")
val releaseSigningReady =
    releaseKeystore != null && releaseStorePassword != null &&
    releaseKeyAlias != null && releaseKeyPassword != null

android {
    namespace = "io.github.ddagunts.screencast"
    // Compose BOM 2026.11 (animation 1.13 / material3 1.5) requires
    // compileSdk 37.1+. targetSdk stays at 36 — bumping it opts into new
    // runtime behavior and is a separate change.
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "io.github.ddagunts.screencast"
        minSdk = 26
        targetSdk = 36
        versionCode = 32
        versionName = "0.15.0"
    }

    signingConfigs {
        if (releaseSigningReady) {
            create("release") {
                storeFile = file(releaseKeystore!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (releaseSigningReady) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    packaging {
        resources.excludes += setOf(
            "META-INF/INDEX.LIST",
            "META-INF/io.netty.versions.properties",
        )
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    // Icons-extended is ~1 MB uncompressed but R8 strips unused glyphs in
    // release; debug builds carry the full set. We need Pause/Stop/ContentCopy/
    // Cast/VolumeOff which are not in material-icons-core.
    implementation(libs.compose.material.icons.extended)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)

    implementation(libs.kotlinx.coroutines.android)

    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.auto.head.response)
    implementation(libs.ktor.server.cors)

    // WebRTC mode — isolated from the HLS path; only the webrtc/ package
    // references org.webrtc.*. Adds ~18 MB of native code across 4 ABIs; R8
    // cannot strip native libraries, so debug APKs carry the full payload
    // and release APKs still ship every ABI unless the user builds split APKs.
    implementation(libs.webrtc.sdk.android)
    // Ktor uses SLF4J internally. We don't ship a binding: Ktor 3 gracefully
    // falls back to its built-in no-op and Android's logcat carries our own
    // logI/logE from util.LogRepository. Uncomment and add to the catalog if
    // framework logs are needed: org.slf4j:slf4j-jdk14:2.0.x

    debugImplementation(libs.compose.ui.tooling)

    // Android TV Remote v2: EncryptedFile for the per-app client cert/key
    // (Keystore-derived AES-256-GCM master key). Paired-device metadata
    // lives in plain SharedPreferences. Protobuf message types are hand-rolled
    // in androidtv/AndroidTvProto.kt (mirror of cast/CastMessage.kt) since
    // neither protobuf-gradle-plugin 0.9.5 nor Wire 5 currently support
    // AGP 9's built-in Kotlin — both refuse to apply.
    implementation(libs.androidx.security.crypto)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.org.json)
}

