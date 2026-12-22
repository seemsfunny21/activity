plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }

val stableStorePath = System.getenv("ACTIVITY_KEYSTORE_PATH")
val stableStorePassword = System.getenv("ACTIVITY_KEYSTORE_PASSWORD")
val stableKeyAlias = System.getenv("ACTIVITY_KEY_ALIAS")
val stableKeyPassword = System.getenv("ACTIVITY_KEY_PASSWORD")

android {
    namespace = "gr.seemsfunny.activitybridge"
    compileSdk = 36
    defaultConfig {
        applicationId = "gr.seemsfunny.activitybridge"
        minSdk = 26
        targetSdk = 35
        versionCode = 25
        versionName = "2.5"
    }
    flavorDimensions += "app"
    productFlavors {
        create("activity") {
            dimension = "app"
            applicationId = "gr.seemsfunny.activitybridge"
            manifestPlaceholders["appLabel"] = "Αctivity"
            buildConfigField("boolean", "DIRECT_ZELDA", "false")
            buildConfigField("String", "UPDATE_METADATA", "\"activity-update.json\"")
            buildConfigField("String", "UPDATE_APK_URL", "\"https://github.com/seemsfunny21/applications/releases/download/latest/activity.apk\"")
        }
        create("zelda") {
            dimension = "app"
            versionCode = 29
            versionName = "2.9"
            applicationId = "gr.seemsfunny.zelda"
            manifestPlaceholders["appLabel"] = "Ζelda"
            buildConfigField("boolean", "DIRECT_ZELDA", "true")
            buildConfigField("String", "UPDATE_METADATA", "\"zelda-update.json\"")
            buildConfigField("String", "UPDATE_APK_URL", "\"https://github.com/seemsfunny21/applications/releases/download/latest/zelda.apk\"")
        }
    }
    buildFeatures { buildConfig = true }
    signingConfigs {
        if (!stableStorePath.isNullOrBlank() &&
            !stableStorePassword.isNullOrBlank() &&
            !stableKeyAlias.isNullOrBlank() &&
            !stableKeyPassword.isNullOrBlank()
        ) {
            create("stable") {
                // Keep both APK Signature Schemes v1 and v2 enabled so Android package installers
                // on vendor-customized devices can parse the update consistently.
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

val copyDashboard by tasks.registering(Sync::class) {
    from(rootProject.projectDir.parentFile) { include("index.html","core.js","adapters.js","vault.js","manifest.webmanifest","icon.svg","sw.js") }
    into(layout.buildDirectory.dir("generated/activityDashboard"))
}
android.sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/activityDashboard"))
tasks.named("preBuild").configure { dependsOn(copyDashboard) }
