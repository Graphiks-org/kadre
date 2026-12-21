plugins {
    // Same JVM policy as the backends: toolchain 25, warnings as errors, explicit API, ABI dump.
    id("ygdrasil.conventions.jvm-library")
}

dependencies {
    // `api`: the public surface is typed in kadre's own key vocabulary, so a consumer of this
    // module needs `:kadre` on its compile classpath.
    api(project(":kadre"))

    testImplementation(kotlin("test"))
}
