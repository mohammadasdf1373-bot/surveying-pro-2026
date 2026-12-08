plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.surveyingpro"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.surveyingpro"
        minSdk = 23
        targetSdk = 28
        versionCode = 43
        versionName = "4.3-cache-io-diagnostics"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    // Keep native libraries in the standard Android APK location:
    // lib/arm64-v8a/*.so
    sourceSets {
        getByName("main") {
            jniLibs.srcDirs("src/main/jniLibs")
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.webkit:webkit:1.12.1")
    testImplementation("junit:junit:4.13.2")
}
