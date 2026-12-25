plugins {
    application
    `java-library`
}

description = "Reproducible heads-up simulations and PB1 command line"

dependencies {
    api(project(":poker-engine-agents"))
    implementation(project(":poker-engine-json"))
    implementation(libs.jackson.core)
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

val revision = providers.exec {
    workingDir(rootProject.projectDir)
    commandLine("git", "rev-parse", "HEAD")
    isIgnoreExitValue = true
}.standardOutput.asText.map { it.trim().ifEmpty { "unknown" } }

tasks.processResources {
    inputs.property("revision", revision)
    filesMatching("pokerbaby-revision.txt") {
        expand("revision" to revision.get())
    }
}
