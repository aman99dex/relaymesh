plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

android {
    namespace = "io.github.aman99dex.relaymesh"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.aman99dex.relaymesh"
        minSdk = 26 // Android 8: Wi-Fi Aware + java.util.Base64
        targetSdk = 35
        versionCode = 2
        versionName = "0.2.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") } // phones, and the emulator
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true // libsignal-android requires it
    }
    packaging {
        // The desktop JNI libraries that :core brings along, and libsignal's test hooks.
        resources.excludes += listOf("libsignal_jni*", "signal_jni*")
        jniLibs.excludes += "**/libsignal_jni_testing.so"
        jniLibs.useLegacyPackaging = true // compressed: libsignal is by far the largest part of the APK
    }
    buildFeatures { compose = true }
}

kotlin { jvmToolchain(17) }

dependencies {
    implementation(project(":core"))
    implementation(libs.libsignal.android)
    coreLibraryDesugaring(libs.desugar)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)

    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)
    implementation(libs.sqlcipher)
    implementation(libs.sqlite)

    implementation(libs.zxing.core)
    implementation(libs.zxing.embedded)

    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test)
    androidTestImplementation(libs.test.runner)
    androidTestImplementation(libs.test.rules)
}
