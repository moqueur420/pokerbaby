import java.security.MessageDigest
import java.util.HexFormat

plugins {
    application
    `java-library`
}

description = "Reproducible heads-up simulations and PB1 command line"

val frozenSource = "io/pokerbaby/engine/SeededHands.java"
val frozenRoot = rootProject.file("poker-engine-core/src/test/java")

val verifySeededHands = tasks.register("verifySeededHands") {
    val generator = frozenRoot.resolve(frozenSource)
    inputs.file(generator)
    doLast {
        val hash = MessageDigest.getInstance("SHA-256").digest(generator.readBytes())
        check(HexFormat.of().formatHex(hash) == "ac0ad57aa5cfc0fcf86a89fce3bc8d34cfb2873f7221b9ee1a5f658d4ef5316b") {
            "Unexpected SeededHands.java checksum"
        }
    }
}

// IDEs can import the entire core test directory even when Gradle filters it.
// Give the test-only source set its own directory containing just the verified fixture.
val prepareSeededHands = tasks.register<Sync>("prepareSeededHands") {
    dependsOn(verifySeededHands)
    from(frozenRoot) { include(frozenSource) }
    into(layout.buildDirectory.dir("generated/sources/seededHands/java"))
}

val seededHands = sourceSets.create("seededHands") {
    java.srcDir(prepareSeededHands)
    compileClasspath += sourceSets.main.get().compileClasspath
}

dependencies {
    testImplementation(seededHands.output)
    api(project(":poker-engine-agents"))
    implementation(project(":poker-engine-json"))
    implementation(libs.jackson.core)
}

// Standalone measurement driver. It must not be present on the CLI class path.
sourceSets.create("benchmark") {
    compileClasspath += sourceSets.main.get().output + sourceSets.main.get().compileClasspath
    runtimeClasspath += sourceSets.main.get().runtimeClasspath
}

application {
    mainClass.set("io.pokerbaby.simulation.SimulationCli")
    applicationDefaultJvmArgs = listOf("-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8")
}

tasks.named<JavaExec>("run") {
    workingDir = rootProject.projectDir
}

sourceSets.test {
    resources.srcDir(rootProject.file("examples/p0"))
}

val revision = if (rootProject.file(".git").exists()) {
    providers.exec {
        workingDir(rootProject.projectDir)
        commandLine("git", "rev-parse", "HEAD")
        isIgnoreExitValue = true
    }.standardOutput.asText.map { it.trim().ifEmpty { "unknown" } }
} else {
    providers.provider { "unknown" }
}

tasks.processResources {
    inputs.property("revision", revision)
    filesMatching("pokerbaby-revision.txt") {
        expand("revision" to revision.get())
    }
}
