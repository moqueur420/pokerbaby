plugins {
    `java-library`
}

description = "Poker agent contracts, built-in strategies and per-run registry"

dependencies {
    api(project(":poker-engine-core"))
}

tasks.processTestResources {
    from(rootProject.file("examples/p0/expected/pairs.csv"))
    from(rootProject.file("examples/p1/positions.tsv"))
}
