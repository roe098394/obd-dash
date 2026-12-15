plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "uk.mark.obddash"
    compileSdk = 34

    defaultConfig {
        applicationId = "uk.mark.obddash"
        minSdk = 26
        targetSdk = 34
        // GitHub's build number, so the app can tell when a newer build is out.
        val build = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionCode = build
        versionName = "build $build"
    }

    // Fixed signing key so updates install over the top of the old version.
    signingConfigs {
        create("dash") {
            storeFile = file("dash.keystore")
            storePassword = "c1dash"
            keyAlias = "c1dash"
            keyPassword = "c1dash"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("dash")
        }
        release {
            isMinifyEnabled = false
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
    // Radio player: handles AAC, HLS and http->https redirects that MediaPlayer can't.
    implementation("androidx.media3:media3-exoplayer:1.3.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.3.1")
    // Live Rusty: the ElevenLabs live-chat connection (WebSocket).
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Scan: reads the address off the iPhone's screen, offline (model built in, no Play Services needed).
    implementation("com.google.mlkit:text-recognition:16.0.1")
}
