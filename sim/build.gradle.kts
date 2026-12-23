// Runs the real Router from :core over simulated radios in virtual time.
plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

kotlin { jvmToolchain(17) }

dependencies {
    implementation(project(":core"))
    testImplementation(kotlin("test"))
}

application { mainClass = "io.github.aman99dex.relaymesh.sim.MainKt" }

// Rewrites the tables in docs/benchmarks.md. The same seeds give the same file on every machine; CI checks that.
tasks.named<JavaExec>("run") { args = listOf(rootProject.file("docs/benchmarks.md").path) }
tasks.test { useJUnitPlatform() }
