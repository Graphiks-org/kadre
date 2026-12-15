plugins {
    id("ygdrasil.conventions.kmp-library")
    id("ygdrasil.conventions.kmp-publish")
    id("ygdrasil.conventions.kmp-dokka")
    id("dev.opensavvy.dokka-mkdocs") version "0.6.3"
}

kotlin {
    sourceSets {
        commonTest.dependencies {
            implementation(kotlin("test"))
            // Portable time control: the backend conformance suite will await surface events with a
            // timeout, and `@Timeout` does not exist on Kotlin/Native.
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
        }
        jvmTest.dependencies {
            // Parameterized tests live in jupiter-params, which kotlin-test-junit5 does not pull in.
            // Pinned to the jupiter version that kotlin-test-junit5 2.4.10 resolves; the BOM is not
            // reachable from a source-set dependency block.
            implementation("org.junit.jupiter:junit-jupiter-params:5.10.1")
        }
    }
}

// JUnit 5 on the JVM variants: parameterized tests, timeouts and tags. Kotlin's test variant
// selection follows this task configuration, so `kotlin("test")` resolves to its jupiter flavour on
// jvmTest while staying on the native runner everywhere else.
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    useJUnitPlatform()
}
