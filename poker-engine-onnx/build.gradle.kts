plugins {
    `java-library`
}

description = "CPU inference for PokerBaby ONNX models"

dependencies {
    api(project(":poker-engine-agents"))
    implementation(libs.onnxruntime)
}
