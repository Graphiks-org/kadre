plugins {
    // Same JVM policy as the backends: toolchain 25, warnings as errors, explicit API, ABI dump.
    id("ygdrasil.conventions.jvm-library")
    // The same convention `:kadre` uses: only its KAR block is multiplatform-specific, so a plain
    // JVM module publishes through it too, rather than through a second POM definition.
    id("ygdrasil.conventions.kmp-publish")
}

dependencies {
    // `api`: the public surface is typed in kadre's own key vocabulary, so a consumer of this
    // module needs `:kadre` on its compile classpath.
    api(project(":kadre"))

    testImplementation(kotlin("test"))
}

// The convention carries the repository-wide description; this module says what it is.
mavenPublishing {
    pom {
        description.set("Linux evdev keycode vocabulary for kadre")
    }
}
