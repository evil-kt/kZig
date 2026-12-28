plugins { id("org.kzig") }

kzig {
    sourceDirectory.set(layout.projectDirectory.dir("../modules/app"))
    dependency("math", layout.projectDirectory.dir("../modules/lib"))
    baseName.set("answer")
    emitHeader.set(true)
    noRuntime.set(true)
}
