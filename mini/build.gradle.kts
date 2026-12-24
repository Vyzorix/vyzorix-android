// :mini — a headless bootstrap agent: updates + push notifications only, no
// container engines, no rootfs. Same applicationId and signing key as :app, with a
// lower versionCode, so the full agent installs over it as an update.

import java.io.File

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.google.services)
}

fun prop(
    name: String,
    env: String,
): String = (findProperty(name) as String?) ?: System.getenv(env) ?: ""

fun cloudBaseUrl(): String = prop("cloudBaseUrl", "VYZORIX_CLOUD_URL")

fun serverPublicKey(): String = prop("serverPublicKey", "VYZORIX_SERVER_KEY")

fun appCheckDebugToken(): String = prop("appCheckDebugToken", "VYZORIX_APP_CHECK_DEBUG_TOKEN")

fun signingValue(
    property: String,
    env: String,
): String? = (findProperty(property) as String?) ?: System.getenv(env)

fun releaseKeystoreFile(): File? =
    signingValue("keystoreFile", "VYZORIX_KEYSTORE_FILE")
        ?.let { rootProject.file(it) }
        ?.takeIf { it.isFile }

/**
 * SPKI SHA-256 pins for the cloud host, comma separated. Empty disables pinning;
 * see doc/TLS_PINNING.md for the rotation procedure.
 */
fun tlsPins(): String =
    (findProperty("tlsPins") as String?)
        ?: System.getenv("VYZORIX_TLS_PINS")
        ?: ""

fun miniVersionCode(): Int = (findProperty("miniVersionCode") as String?)?.toInt() ?: 1

fun miniVersionName(): String = (findProperty("miniVersionName") as String?) ?: "0.0.1-mini"

android {
    namespace = "com.vyzorix.mini"
    compileSdk =
        libs.versions.android.compileSdk
            .get()
            .toInt()

    defaultConfig {
        applicationId = "com.vyzorix.agent"
        minSdk =
            libs.versions.android.minSdk
                .get()
                .toInt()
        // Modern target so the install has no "built for an older Android" friction;
        // the full agent returns to 28 when it updates this package.
        targetSdk = 34
        versionCode = miniVersionCode()
        versionName = miniVersionName()

        buildConfigField("int", "VERSION_CODE", "${miniVersionCode()}")
        buildConfigField("String", "VERSION_NAME", "\"${miniVersionName()}\"")
        buildConfigField("String", "CLOUD_BASE_URL", "\"${cloudBaseUrl()}\"")
        // SPKI pins for the cloud host; empty leaves the transport unpinned.
        buildConfigField("String", "TLS_PINS", "\"${tlsPins()}\"")
        buildConfigField("String", "SERVER_PUBLIC_KEY", "\"${serverPublicKey()}\"")
        buildConfigField("String", "APP_CHECK_DEBUG_TOKEN", "\"${appCheckDebugToken()}\"")
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        releaseKeystoreFile()?.let { store ->
            create("release") {
                storeFile = store
                storePassword = signingValue("keystorePassword", "VYZORIX_KEYSTORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "VYZORIX_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "VYZORIX_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        getByName("debug") {
            isMinifyEnabled = false
            isDebuggable = true
        }
        getByName("release") {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = false
            isShrinkResources = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // Reuses the cloud connector: enrollment, the WebSocket, the update client and
    // the command dispatcher. It pulls :android-core (code + native PTY), but no
    // rootfs/engine assets — those live only in :app.
    implementation(project(":cloud-connector"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.messaging)
    implementation(libs.firebase.analytics)
    implementation(libs.firebase.appcheck.playintegrity)
    implementation(libs.firebase.appcheck.debug)
    implementation(libs.okhttp)
}
