plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
}

dependencies {
    api(project(":compiler:core"))
    implementation(libs.gson)
    implementation(project(":compiler:frontend"))
    implementation(project(":compiler:ir"))
    implementation(project(":compiler:lowering"))
    implementation(project(":compiler:analysis"))
    implementation(project(":compiler:backend:zig"))
    runtimeOnly(project(":sdk:core"))
}

tasks.test {
    inputs.dir(rootProject.file("tests/testData"))
    inputs.dir(rootProject.file("tests/tasks"))
}
