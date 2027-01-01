// Ζelda — standalone Android app, rebuilt from scratch (v4.0).
// This module is a separate program from the Activity launcher (:app,
// gr.seemsfunny.activitybridge). It keeps the established Zelda identity
// (applicationId gr.seemsfunny.zelda) and the same release signing key, so
// it installs as an in-place upgrade over the previous zelda.apk and keeps
// the player's WebView storage, tokens, widgets and local health history.
plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }

val stableStorePath = System.getenv("ACTIVITY_KEYSTORE_PATH")
val stableStorePassword = System.getenv("ACTIVITY_KEYSTORE_PASSWORD")
val stableKeyAlias = System.getenv("ACTIVITY_KEY_ALIAS")
val stableKeyPassword = System.getenv("ACTIVITY_KEY_PASSWORD")

android {
    namespace = "gr.seemsfunny.zelda"
    compileSdk = 36
    defaultConfig {
        applicationId = "gr.seemsfunny.zelda"
        minSdk = 26
        targetSdk = 35
        // Previous published zelda.apk was versionCode 38 / 4.7; 39 upgrades it.
        versionCode = 39
        versionName = "4.8"
    }
    signingConfigs {
        if (!stableStorePath.isNullOrBlank() &&
            !stableStorePassword.isNullOrBlank() &&
            !stableKeyAlias.isNullOrBlank() &&
            !stableKeyPassword.isNullOrBlank()
        ) {
            create("stable") {
                // Keep both APK Signature Schemes v1 and v2 enabled so Android
                // package installers on vendor-customized devices can parse
                // the update consistently (same as the previous zelda.apk).
                enableV1Signing = true
                enableV2Signing = true
                storeFile = file(stableStorePath)
                storePassword = stableStorePassword
                keyAlias = stableKeyAlias
                keyPassword = stableKeyPassword
            }
        }
    }
    buildTypes {
        getByName("debug") {
            if (signingConfigs.findByName("stable") != null) {
                signingConfig = signingConfigs.getByName("stable")
            }
        }
        getByName("release") {
            isDebuggable = false
            if (signingConfigs.findByName("stable") != null) {
                signingConfig = signingConfigs.getByName("stable")
            }
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.health.connect:connect-client:1.1.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("androidx.webkit:webkit:1.12.1")
}
