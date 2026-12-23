plugins {
    `java-library`
}

description = "JSON serialization of poker hand histories"

dependencies {
    api(project(":poker-engine-core"))
    implementation(libs.jackson.core)
}

sourceSets.test {
    resources.srcDir(rootProject.file("examples/p0"))
}

val verifyJsonDependencies = tasks.register("verifyJsonDependencies") {
    group = "verification"
    description = "Checks that Jackson Core is the only external JSON runtime dependency"
    val expected = libs.jackson.core.get().toString()
    val modules = configurations.runtimeClasspath.get().incoming.artifacts.resolvedArtifacts.map { artifacts ->
        artifacts.mapNotNull { it.id.componentIdentifier as? ModuleComponentIdentifier }
            .map { it.displayName }.sorted()
    }
    inputs.property("runtimeModules", modules)
    doLast {
        check(modules.get() == listOf(expected)) { "Unexpected JSON dependencies: ${modules.get()}" }
    }
}

tasks.check {
    dependsOn(verifyJsonDependencies)
}
