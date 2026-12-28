pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { mavenCentral() }
}

rootProject.name = "kZig"
include(
    ":sdk:core",
    ":compiler:core",
    ":compiler:frontend",
    ":compiler:ir",
    ":compiler:lowering",
    ":compiler:analysis",
    ":compiler:backend:zig",
    ":compiler:driver",
    ":tools:cli",
    ":tools:gradle-plugin",
)

// Use a locally supplied IntelliJ SDK. Ordinary compiler builds never fetch an IDE.
if (providers.gradleProperty("kzig.ideaHome").isPresent) {
    include(":tools:intellij-plugin")
}
