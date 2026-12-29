plugins {
    application
}

description = "Local Java runner for PokerBaby training series"

dependencies {
    implementation(project(":poker-engine-simulation"))
    implementation(project(":poker-engine-onnx"))
    implementation(libs.jackson.databind)
}

application {
    mainClass.set("io.pokerbaby.training.TrainingCli")
    applicationDefaultJvmArgs = listOf("-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8")
}

tasks.processResources {
    from(rootProject.file("examples/p1/positions.tsv"))
}

// Python launches the installed application using the same JDK as Gradle's run task.
val trainingJava = javaToolchains.launcherFor(java.toolchain)
val javaPath = layout.buildDirectory.file("launcher/java.txt")
tasks.installDist {
    // Loaded DLLs cannot be deleted by the exiting JVM on Windows. Reuse
    // one copy from the pinned runtime instead of leaking a copy per job.
    if (System.getProperty("os.name").startsWith("Windows") &&
        System.getProperty("os.arch") in listOf("amd64", "x86_64")) {
        from(configurations.runtimeClasspath.map { files ->
            zipTree(files.single { it.name.startsWith("onnxruntime-") })
        }) {
            include("ai/onnxruntime/native/win-x64/*.dll")
            eachFile { path = "native/$name" }
            includeEmptyDirs = false
        }
    }
    outputs.file(javaPath)
    inputs.property("launcher", trainingJava.map { it.executablePath.asFile.absolutePath })
    doLast {
        val file = javaPath.get().asFile
        file.parentFile.mkdirs()
        file.writeText(trainingJava.get().executablePath.asFile.absolutePath)
    }
}
