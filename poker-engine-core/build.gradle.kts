import org.gradle.testing.jacoco.tasks.JacocoCoverageVerification

plugins {
    `java-library`
}

description = "Deterministic heads-up poker engine with no runtime dependencies"

val benchmark = sourceSets.create("benchmark") {
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().output
}

tasks.register<JavaExec>("benchmarkEvaluator") {
    group = "verification"
    description = "Runs an initial single-thread evaluator throughput measurement outside tests and coverage"
    dependsOn(benchmark.classesTaskName)
    classpath = benchmark.runtimeClasspath
    mainClass.set("io.pokerbaby.benchmark.HandEvaluatorBenchmark")
    javaLauncher.set(javaToolchains.launcherFor(java.toolchain))
    jvmArgs("-Xms512m", "-Xmx512m", "-XX:ActiveProcessorCount=1", "-XX:+UseSerialGC")
}

tasks.register<JavaExec>("benchmarkValues") {
    group = "verification"
    description = "Measures chip updates and seeded shuffle without the full-hand scenarios"
    classpath = benchmark.runtimeClasspath
    mainClass.set("io.pokerbaby.benchmark.ValueBenchmark")
    javaLauncher.set(javaToolchains.launcherFor(java.toolchain))
    jvmArgs("-Xms512m", "-Xmx512m", "-XX:ActiveProcessorCount=1", "-XX:+UseSerialGC")
}

tasks.register<JavaExec>("benchmarkHands") {
    group = "verification"
    description = "Measures complete hands with history and player views outside tests and coverage"
    dependsOn(benchmark.classesTaskName)
    classpath = benchmark.runtimeClasspath
    mainClass.set("io.pokerbaby.benchmark.HandEngineBenchmark")
    javaLauncher.set(javaToolchains.launcherFor(java.toolchain))
    jvmArgs("-Xms512m", "-Xmx512m", "-XX:ActiveProcessorCount=1", "-XX:+UseSerialGC")
}

dependencies {
    testImplementation(libs.junit.platform.launcher)
    "benchmarkImplementation"("org.openjdk.jmh:jmh-core:1.37")
    "benchmarkAnnotationProcessor"("org.openjdk.jmh:jmh-generator-annprocess:1.37")
}

tasks.register<JavaExec>("jmh") {
    group = "verification"
    classpath = benchmark.runtimeClasspath
    mainClass.set("org.openjdk.jmh.Main")
    javaLauncher.set(javaToolchains.launcherFor(java.toolchain))
}

val inventory = tasks.register<JavaExec>("discoverSlowTests") {
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("io.pokerbaby.engine.SlowInventory")
    javaLauncher.set(javaToolchains.launcherFor(java.toolchain))
    args(sourceSets.test.get().output.classesDirs.singleFile,
        layout.buildDirectory.file("slow-discovered.tsv").get().asFile)
}

tasks.named("slowTest") { dependsOn(inventory) }

val productionClasses = sourceSets.main.get().output.classesDirs.asFileTree.matching {
    include("**/*.class")
    exclude("**/package-info.class")
}

tasks.named<JacocoCoverageVerification>("jacocoTestCoverageVerification") {
    dependsOn(tasks.named("test"))
    onlyIf("The core contains production classes") { !productionClasses.isEmpty }
    violationRules {
        rule {
            limit {
                counter = "LINE"
                value = "COVEREDRATIO"
                minimum = "0.90".toBigDecimal()
            }
        }
    }
}

tasks.register<JacocoCoverageVerification>("optimizationCoverage") {
    group = "verification"
    dependsOn(tasks.test)
    executionData(tasks.test.get())
    sourceSets(sourceSets.main.get())
    violationRules {
        rule {
            limit {
                counter = "LINE"
                minimum = "0.98".toBigDecimal()
            }
        }
    }
}

tasks.named("check") {
    dependsOn(tasks.named("jacocoTestCoverageVerification"))
}
