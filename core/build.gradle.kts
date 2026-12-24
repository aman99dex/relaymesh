// Pure Kotlin/JVM: no Android imports allowed here, so it unit-tests on any PC in seconds.
plugins { alias(libs.plugins.kotlin.jvm) }

kotlin { jvmToolchain(17) }

dependencies {
    implementation(libs.bouncycastle)
    // Ships JNI libraries for Linux x64, macOS and Windows x64. Android gets its own from libsignal-android.
    implementation(libs.libsignal.client)
    testImplementation(kotlin("test"))
}

tasks.test { useJUnitPlatform() }
