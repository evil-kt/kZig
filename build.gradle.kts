import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

plugins {
    `java-base`
    alias(libs.plugins.kotlin.jvm) apply false
}

allprojects {
    group = "org.kzig"
    version = "0.1.0-dev"
}

val catalog = libs
subprojects {
    pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
        extensions.configure<KotlinJvmProjectExtension> {
            jvmToolchain(21)
        }
        dependencies {
            add("testImplementation", platform(catalog.junit.bom))
            add("testImplementation", catalog.kotlin.test)
            add("testRuntimeOnly", catalog.junit.engine)
            add("testRuntimeOnly", catalog.junit.launcher)
        }
        tasks.withType<Test>().configureEach {
            useJUnitPlatform()
            systemProperty("kzig.testData", rootProject.file("tests/testData").absolutePath)
            maxHeapSize = "1g"
        }
    }
}

tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

tasks.check {
    dependsOn(subprojects.filter { it.buildFile.exists() }.map { "${it.path}:check" })
}

apply(from = "gradle/verification.gradle.kts")
