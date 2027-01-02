plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
}

dependencies {
    implementation(project(":compiler:core"))
    api(libs.compiler.embeddable)
}

// Bootstrap the Core SDK and the optional application IR cache. No JS is emitted.
val klibBuiltins = configurations.create("klibBuiltins") {
    isCanBeConsumed = false
}
dependencies {
    klibBuiltins("org.jetbrains.kotlin:kotlin-stdlib-js:${libs.versions.kotlin.get()}@klib")
}
tasks.processResources {
    // The bootstrap is built before the SDK JAR exists. Standalone Core KLIBs
    // carry the same upstream notices as the source and CLI distributions.
    from(rootProject.layout.projectDirectory.dir("sdk/core/upstream")) {
        include("LICENSE.txt", "NOTICE.txt", "COPYRIGHT.txt")
        into("kzig/bootstrap/kotlin")
    }
    from(rootProject.layout.projectDirectory.dir("runtime/zig")) {
        include("*.zig")
        into("kzig/zig")
    }
    from(rootProject.file("runtime/stdlib/zig_closure.zig")) {
        into("kzig")
    }
    from(klibBuiltins) {
        into("kzig")
        rename { "kotlin.klib" }
    }
}
