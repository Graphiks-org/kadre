import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.kotlin.multiplatform.library")
    id("maven-publish")
}

kotlin {
    applyDefaultHierarchyTemplate()
    jvmToolchain(25)
    android {
        compileSdk = 37
        minSdk = 24
        namespace = "org.graphiks.kadre.foundation"
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
        withHostTest {
        }
    }
    jvm()
    iosArm64()
    iosSimulatorArm64()
    explicitApi()
    compilerOptions {
        freeCompilerArgs.add("-Xconsistent-data-class-copy-visibility")
    }
    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    abiValidation()
    sourceSets {
        commonMain.dependencies {
            api(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

// Le marquage expérimental se vérifie sur les sources (le dump ABI ne montre pas
// les annotations) : le test lit la racine des sources communes.
tasks.named<Test>("jvmTest") {
    systemProperty(
        "kadre.foundation.sourceRoot",
        layout.projectDirectory.dir("src/commonMain/kotlin/org/graphiks/kadre").asFile.absolutePath,
    )
}

publishing {
    repositories {
        maven {
            name = "contractTest"
            url = rootProject.layout.buildDirectory.dir("kadre-contract-repository").get().asFile.toURI()
        }
    }
}

// Les variantes natives iOS ne se publient que depuis un hôte Apple : un hôte
// non-Apple ne produit pas les klibs.
if (!org.gradle.internal.os.OperatingSystem.current().isMacOsX) {
    tasks.configureEach {
        val nativePublicationTask = name.startsWith("publish") && name.contains("Ios")
        val nativeMetadataTask = name.startsWith("generateMetadataFileFor") && name.contains("Ios")
        if (nativePublicationTask || nativeMetadataTask) {
            enabled = false
        }
    }
}
