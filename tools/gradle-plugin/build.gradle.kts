plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-gradle-plugin`
}

dependencies {
    implementation(project(":compiler:driver"))
}

gradlePlugin {
    plugins {
        create("kzig") {
            id = "org.kzig"
            displayName = "kZig source compiler"
            description = "Compiles kZig sources and source dependencies to Zig through the embedded compiler."
            implementationClass = "org.kzig.gradle.KZigPlugin"
        }
    }
}
