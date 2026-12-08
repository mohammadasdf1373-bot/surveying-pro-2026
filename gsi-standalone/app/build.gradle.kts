plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.surveyingpro"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.surveyingpro.gsi"
        minSdk = 23
        targetSdk = 28
        versionCode = 1
        versionName = "1.0-gsi-test"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("com.github.mik3y:usb-serial-for-android:v3.8.1")
}
