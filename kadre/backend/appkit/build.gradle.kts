plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("maven-publish")
}

group = "org.graphiks.kadre.internal"

kotlin {
    jvmToolchain(25)
    jvm()
    explicitApi()

    sourceSets {
        jvmMain.dependencies {
            api(project(":kadre:runtime"))
            implementation(libs.kffi.objc)
        }
        // This module is selected only for the macOS AppKit backend. Opt in explicitly to
        // KFFI declarations that carry availability metadata for other Apple platforms.
        jvmMain.languageSettings {
            optIn("org.graphiks.kffi.objc.PlatformAvailability")
        }
        val jvmTest by getting {
            dependencies {
                implementation(kotlin("test"))
                // the process controller's owned root scope lives on Dispatchers.Main:
                // the standalone-run tests install a Main dispatcher with setMain
                implementation(libs.kotlinx.coroutines.test)
                implementation(project(":kadre:platform:desktop"))
            }
        }
        jvmTest.languageSettings {
            optIn("org.graphiks.kffi.objc.PlatformAvailability")
        }
    }
}

if (System.getProperty("os.name", "").let { name ->
        name.contains("Mac", ignoreCase = true) || name.contains("Darwin", ignoreCase = true)
    }
) {
    val requireFullscreenTerminalCallbacks = System.getProperty(
        "kadre.appkit.requireFullscreenTerminalCallbacks",
        "true",
    ).also { value ->
        require(value == "true" || value == "false") {
            "kadre.appkit.requireFullscreenTerminalCallbacks must be true or false"
        }
    }
    val jvmTest = tasks.named<Test>("jvmTest") {
        jvmArgs(
            "-XstartOnFirstThread",
            "--enable-native-access=ALL-UNNAMED",
            "-XX:ErrorFile=${layout.buildDirectory.file("ci-diagnostics/hs_err_pid%p.log").get().asFile.absolutePath}",
        )
        systemProperty("kadre.appkit.requireFullscreenTerminalCallbacks", requireFullscreenTerminalCallbacks)
        // Process-owning loop/activation proofs must each run in a fresh process.
        filter.excludeTestsMatching(
            "org.graphiks.kadre.internal.appkit.AppKitBackendProviderTest.realKffiStandaloneLoopStartsAndStopsOnMacOs",
        )
        filter.excludeTestsMatching(
            "org.graphiks.kadre.internal.appkit.KffiAppKitStandaloneActivationMacOsTest",
        )
        filter.excludeTestsMatching(
            "org.graphiks.kadre.internal.appkit.AppKitExperimentalDomainsUnsupportedTest",
        )
        forkEvery = 1
    }
    val appKitStandaloneLoopTest = tasks.register<Test>("appKitStandaloneLoopTest") {
        group = "verification"
        description = "Runs process-owning AppKit standalone-loop and activation proofs in isolated JVMs."
        testClassesDirs = jvmTest.get().testClassesDirs
        classpath = jvmTest.get().classpath
        jvmArgs(
            "-XstartOnFirstThread",
            "--enable-native-access=ALL-UNNAMED",
            "-XX:ErrorFile=${layout.buildDirectory.file("ci-diagnostics/hs_err_pid%p.log").get().asFile.absolutePath}",
        )
        filter.includeTestsMatching(
            "org.graphiks.kadre.internal.appkit.AppKitBackendProviderTest.realKffiStandaloneLoopStartsAndStopsOnMacOs",
        )
        filter.includeTestsMatching(
            "org.graphiks.kadre.internal.appkit.KffiAppKitStandaloneActivationMacOsTest",
        )
        filter.includeTestsMatching(
            "org.graphiks.kadre.internal.appkit.AppKitExperimentalDomainsUnsupportedTest",
        )
        forkEvery = 1
        reports.junitXml.outputLocation.set(layout.buildDirectory.dir("test-results/appKitStandaloneLoopTest"))
    }
    val appKitNativeTests = tasks.register("appKitNativeTests") {
        group = "verification"
        description = "Runs the AppKit unit suite and its process-owning standalone proofs."
        dependsOn(jvmTest, appKitStandaloneLoopTest)
    }
    tasks.named("check") {
        dependsOn(appKitNativeTests)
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
