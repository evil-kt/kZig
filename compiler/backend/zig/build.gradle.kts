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
    // Build the TLS-free variants once when packaging the compiler. The
    // application backend only selects whole Zig resources.
    from(rootProject.file("runtime")) {
        include("gc/entry.zig", "gc/handles.zig", "gc/shared_entry.zig", "stdlib/closure.zig", "exception/trace.zig", "exception/flow.zig", "platform/hosted.zig")
        filter { line: String ->
            line.replace("threadlocal var", "var")
                .replace("const kzt_single_threaded = false;", "const kzt_single_threaded = true;")
        }
        into("runtime-st")
    }
}
