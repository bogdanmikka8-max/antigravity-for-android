plugins {
    id("com.android.application")
}

android {
    namespace = "com.antigravity.client"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.antigravity.client"
        // targetSdk 28 is REQUIRED: it is the last version where Android
        // allows exec() of binaries unpacked into the app's filesDir.
        minSdk = 24
        targetSdk = 28
        versionCode = 220
        versionName = "2.2"
    }

    signingConfigs {
        create("release") {
            // Keystore is generated locally; see scripts/make_keystore.sh
            storeFile = file("../keystore/antigravity.jks")
            storePassword = "antigravity"
            keyAlias = "antigravity"
            keyPassword = "antigravity"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Keep the bundled runtime uncompressed/unmangled: aapt2 must not
    // compress .so assets — they are extracted and exec'd on device.
    androidResources {
        noCompress += listOf("so", "crt", "conf", "pbtxt")
    }

    lint {
        // targetSdk 28 is intentional (exec from filesDir); we do not
        // distribute via Google Play, so its targetSdk policy does not apply.
        disable += "ExpiredTargetSdkVersion"
        checkReleaseBuilds = false
    }

    sourceSets {
        getByName("main") {
            assets.srcDir("src/main/assets")
        }
    }
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    // JSON parsing
    implementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
}
