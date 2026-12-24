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
