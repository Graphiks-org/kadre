@file:OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
package ygdrasil.conventions

plugins {
    id("org.jetbrains.kotlin.jvm")
}

kotlin {
    jvmToolchain(25)

    // Same policy as the multiplatform convention: a library that ships warnings ships defects, so
    // every Kotlin compilation of every module applying this convention fails instead.
    compilerOptions {
        allWarningsAsErrors.set(true)
    }

    // Public API must be declared, not inferred: an omitted visibility modifier or return type is a
    // silent widening of the contract that reviewers cannot see in a diff.
    explicitApi()

    // Freeze the ABI in api/. Calling the DSL function is what enables it; the old `enabled`
    // property was removed.
    abiValidation {
    }
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

// JUnit 5 for every JVM test: parameterized tests, timeouts and tags.
tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}
