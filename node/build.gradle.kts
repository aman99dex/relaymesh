// A headless node, so the protocol can be run and watched without a phone.
plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

kotlin { jvmToolchain(17) }

dependencies { implementation(project(":core")) }

application {
    mainClass = "io.github.aman99dex.relaymesh.node.MainKt"
    applicationName = "relaymesh"
}

tasks.register<JavaExec>("demo") {
    group = "application"
    description = "Runs A, B and C as separate processes, where A and C only share B, and checks what happens."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "io.github.aman99dex.relaymesh.node.DemoKt"
}
