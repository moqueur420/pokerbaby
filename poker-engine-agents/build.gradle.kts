plugins {
    `java-library`
}

description = "Poker agent contracts and per-run strategy registry"

dependencies {
    api(project(":poker-engine-core"))
}
