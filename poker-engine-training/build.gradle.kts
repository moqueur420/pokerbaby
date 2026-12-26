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

// Python launches the installed application using the same JDK as Gradle's run task.
val trainingJava = javaToolchains.launcherFor(java.toolchain)
val javaPath = layout.buildDirectory.file("launcher/java.txt")
tasks.installDist {
    outputs.file(javaPath)
    inputs.property("launcher", trainingJava.map { it.executablePath.asFile.absolutePath })
    doLast {
        val file = javaPath.get().asFile
        file.parentFile.mkdirs()
        file.writeText(trainingJava.get().executablePath.asFile.absolutePath)
    }
}
