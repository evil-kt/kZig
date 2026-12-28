plugins { alias(libs.plugins.kotlin.jvm) }

dependencies {
    implementation(project(":compiler:core"))
    implementation(project(":compiler:ir"))
}

tasks.processResources {
    from(rootProject.file("runtime")) {
        include("**/*.zig")
        exclude("**/*_test.zig", "**/*_bench.zig")
        into("runtime")
    }
}
