@file:Suppress("UnstableApiUsage")
@file:OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
package ygdrasil.conventions

import com.android.build.api.variant.KotlinMultiplatformAndroidComponentsExtension

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.kotlin.multiplatform.library")
}

kotlin {
    jvmToolchain(25)

    // A library that ships warnings ships defects: deprecations, unchecked casts and redundant
    // branches reach consumers as noise in their own builds. Every Kotlin compilation of every
    // module applying this convention fails instead.
    compilerOptions {
        allWarningsAsErrors.set(true)
    }

    // Public API must be declared, not inferred: an omitted visibility modifier or return type is a
    // silent widening of the contract that reviewers cannot see in a diff.
    explicitApi()

    // Freeze the ABI in api/. The Kotlin Gradle plugin does this natively since 2.2, for JVM and
    // klib targets alike, so an accidental signature change fails `checkKotlinAbi` instead of
    // reaching consumers in a patch release. Calling the DSL function is what enables it; the old
    // `enabled` property was removed.
    abiValidation {
    }

    android {}

    jvm()

    iosArm64()
    iosSimulatorArm64()
}

extensions.configure<KotlinMultiplatformAndroidComponentsExtension> {
    finalizeDsl(
        org.gradle.api.Action<com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryExtension> {
            namespace = "org.graphiks.kadre"
            compileSdk = 37
            minSdk = 24
        }
    )
}
