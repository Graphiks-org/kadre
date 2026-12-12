import org.gradle.jvm.tasks.Jar
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.BaseKotlinCompile
import org.jetbrains.kotlin.gradle.tasks.KotlinCompileCommon
import java.io.File

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.kotlin.multiplatform.library")
    id("maven-publish")
}

group = "org.graphiks.kadre.internal"

// Le `commonMain` de ce module consomme des déclarations `internal` de
// `foundation` : chaque cible friende le jar (ou le klib) de foundation.
val foundationJvmJar = project(":kadre:foundation").tasks.named<Jar>("jvmJar")
val foundationProject = project(":kadre:foundation")
val foundationAllMetadataJar = foundationProject.tasks.named<Jar>("allMetadataJar")
val foundationCommonMainMetadata = foundationProject.layout.buildDirectory.dir("classes/kotlin/metadata/commonMain")
val foundationAndroidClassesJar = foundationProject.layout.buildDirectory.file(
    "intermediates/compile_library_classes_jar/androidMain/bundleAndroidMainClassesToCompileJar/classes.jar",
)

kotlin {
    applyDefaultHierarchyTemplate()
    jvmToolchain(25)
    android {
        compileSdk = 37
        minSdk = 24
        namespace = "org.graphiks.kadre.internal.runtime"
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
    sourceSets {
        val jvmCommonMain by creating {
            dependsOn(commonMain.get())
            kotlin.srcDir("src/jvmCommon/kotlin")
        }
        jvmMain.get().dependsOn(jvmCommonMain)
        androidMain.get().dependsOn(jvmCommonMain)
        commonMain.dependencies {
            api(project(":kadre:foundation"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
        jvmTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

// Le test structurel qui prouve l'absence des managers expérimentaux lit les classes compilées.
tasks.named<Test>("jvmTest") {
    systemProperty(
        "kadre.runtime.classesDir",
        layout.buildDirectory.dir("classes/kotlin/jvm/main/org/graphiks/kadre/internal/runtime").get().asFile.absolutePath,
    )
}

tasks.withType<BaseKotlinCompile>().configureEach {
    if (name.endsWith("Jvm")) {
        dependsOn(foundationJvmJar)
        friendPaths.from(foundationJvmJar.flatMap(Jar::getArchiveFile))
    }
    if (name == "compileAndroidMain" || name == "compileAndroidHostTest") {
        dependsOn(foundationProject.tasks.named("compileAndroidMain"))
        dependsOn(foundationProject.tasks.named("bundleAndroidMainClassesToCompileJar"))
        friendPaths.from(foundationAndroidClassesJar)
    }
}

// friend natif : `KotlinNativeCompile.friendPaths` n'existe pas, le canal
// qui marche est `-friend-modules=<klib>` sur compilerOptions.freeCompilerArgs.
val foundationNativeTargets = listOf("IosArm64", "IosSimulatorArm64")
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinNativeCompile>().configureEach {
    val targetSegment = foundationNativeTargets.firstOrNull { name.endsWith(it) } ?: return@configureEach
    val kotlinClassesDir = layout.buildDirectory.dir("classes/kotlin/${targetSegment.replaceFirstChar(Char::lowercase)}/main/klib")
    val ownMainKlib = kotlinClassesDir.map { it.dir(project.name) }
    val foundationMainKlib = foundationProject.layout.buildDirectory
        .dir("classes/kotlin/${targetSegment.replaceFirstChar(Char::lowercase)}/main/klib/${foundationProject.name}")
    dependsOn(foundationProject.tasks.named("compileKotlin$targetSegment"))
    compilerOptions.freeCompilerArgs.add(
        ownMainKlib.zip(foundationMainKlib) { own, foundation ->
            "-friend-modules=${own.asFile.absolutePath}${File.pathSeparator}${foundation.asFile.absolutePath}"
        },
    )
}

tasks.withType<KotlinCompileCommon>().configureEach {
    if (name == "compileCommonMainKotlinMetadata") {
        dependsOn(foundationAllMetadataJar)
        friendPaths.from(foundationCommonMainMetadata)
    }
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
