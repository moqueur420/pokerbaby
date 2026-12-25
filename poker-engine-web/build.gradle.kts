plugins {
    application
}

description = "Local browser interface for playing against a poker agent"

dependencies {
    implementation(project(":poker-engine-core"))
    implementation(project(":poker-engine-agents"))
}

// The JDK otherwise writes a generic HTML 400 before our exact host + port
// allowlist can return INVALID_HOST. Scope this to the web application and its tests.
val validateInHandler = "-Dsun.net.httpserver.disableHostValidation=true"

tasks.withType<Test>().configureEach {
    jvmArgs(validateInHandler)
}

application {
    mainClass.set("io.pokerbaby.web.PokerBabyWeb")
    applicationDefaultJvmArgs = listOf("-Dfile.encoding=UTF-8", validateInHandler)
}

// Play.bat starts the server independently of Gradle, with the same Java toolchain as run.
val tableJava = javaToolchains.launcherFor(java.toolchain)
val tableJavaPath = layout.buildDirectory.file("launcher/java.txt")
tasks.register("prepareTable") {
    group = "application"
    description = "Prepares the local table distribution and records the Java executable for Play.bat"
    dependsOn("installDist")
    doLast {
        val target = tableJavaPath.get().asFile
        target.parentFile.mkdirs()
        target.writeText(tableJava.get().executablePath.asFile.absolutePath)
    }
}
