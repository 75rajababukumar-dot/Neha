plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.rajababu.neha"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.rajababu.neha"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"

        // Keep the APK smaller: Vosk ships native libs for 4 ABIs, real phones need only these two.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    // The .glb model and the Vosk model are big binary assets; don't re-compress them.
    androidResources {
        noCompress += listOf("glb", "mdl", "fst", "conf", "mat", "int", "dubm", "stats", "ie", "txt")
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.security.crypto)
    implementation(libs.androidx.webkit)
    implementation(libs.okhttp)

    // Vosk offline wake-word spotter (JNA is required at runtime on Android)
    implementation("net.java.dev.jna:jna:5.13.0@aar")
    implementation(libs.vosk.android)
}
