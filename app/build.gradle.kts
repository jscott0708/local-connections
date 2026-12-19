import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Signing details live OUTSIDE the repo: create keystore.properties next to this project (see docs/INSTALL.md).
val ksProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "org.ims.runlogger"
    compileSdk = 34

    defaultConfig {
        applicationId = "org.ims.runlogger"
        minSdk = 31          // TODO-VERIFY: set to the Kompakt's real API level (Settings > About)
        targetSdk = 34
        // Every GitHub build gets the next number, so the app can tell when a newer build exists.
        val run = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
        versionCode = run
        versionName = "1.0.$run"
    }

    signingConfigs {
        // Fixed key for the GitHub debug builds so each build can install over the last one. Not a secret: do not use it for anything else.
        getByName("debug") {
            storeFile = file("ci-debug.keystore"); storePassword = "android"; keyAlias = "androiddebugkey"; keyPassword = "android"
        }
        if (ksProps.containsKey("storeFile")) {
            create("release") {
                storeFile = file(ksProps.getProperty("storeFile"))
                storePassword = ksProps.getProperty("storePassword")
                keyAlias = ksProps.getProperty("keyAlias")
                keyPassword = ksProps.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    // No Google Play Services, no Firebase, no analytics. WorkManager is plain AndroidX and runs without GMS.
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    testImplementation("junit:junit:4.13.2")
}
