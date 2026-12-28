plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
}

dependencies {
    api(project(":compiler:ir"))
    api(libs.compiler.embeddable)
}
