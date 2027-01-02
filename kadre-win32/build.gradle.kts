plugins {
    id("ygdrasil.conventions.jvm-library")
    id("ygdrasil.conventions.kmp-publish")
}

dependencies {
    api(project(":kadre"))
    implementation(libs.kffi.win32)
    testImplementation(kotlin("test"))
}

mavenPublishing {
    pom {
        description.set("Win32 windowing backend for kadre")
    }
}

// kffi-win32 reaches User32 and Kernel32 through the Foreign Function and Memory API.
tasks.withType<Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

val win32LifecycleScenario = providers.gradleProperty("win32Scenario").orElse("managed-close").get()
val win32GeometryScenario = providers.gradleProperty("win32GeometryScenario").orElse("runtime-resize").get()
val win32FullscreenScenario = providers.gradleProperty("win32FullscreenScenario")
    .orElse("borderless-roundtrip")
    .get()
val win32DisplaysScenario = providers.gradleProperty("win32DisplaysScenario").orElse("inventory").get()
val win32KeyboardScenario = providers.gradleProperty("win32KeyboardScenario").orElse("posted-input").get()
val win32TextInputScenario = providers.gradleProperty("win32TextInputScenario")
    .orElse("committed-input")
    .get()
val win32GamepadScenario = providers.gradleProperty("win32GamepadScenario").orElse("wiring").get()
val win32PointerScenario = providers.gradleProperty("win32PointerScenario").orElse("posted-pointer").get()
val win32CursorScenario = providers.gradleProperty("win32CursorScenario").orElse("cursor-state").get()
val win32PointerLockScenario = providers.gradleProperty("win32PointerLockScenario")
    .orElse("pointer-lock-state")
    .get()
val win32ExclusivePresentationScenario = providers.gradleProperty("win32ExclusivePresentationScenario")
    .orElse("hidden-roundtrip")
    .get()
val win32ExclusiveLifecycleScenario = providers.gradleProperty("win32ExclusiveLifecycleScenario")
    .orElse("hidden-guards")
    .get()
val win32ExclusiveD3D12Scenario = providers.gradleProperty("win32ExclusiveD3D12Scenario")
    .orElse("exclusive-d3d12-roundtrip")
    .get()
val win32SuspendResumeScenario = providers.gradleProperty("win32SuspendResumeScenario")
    .orElse("initial-hidden")
    .get()
val win32ConformanceScenario = providers.gradleProperty("win32ConformanceScenario")
    .orElse("poll-redraw")
    .get()

tasks.register<JavaExec>("win32WindowLifecycle") {
    group = "verification"
    description = "Drives one Win32 window lifecycle scenario in a separate native process."

    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.graphiks.kadre.win32.Win32WindowLifecycleDriverKt")
    args(win32LifecycleScenario)
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    outputs.upToDateWhen { false }

    onlyIf("Win32 lifecycle scenarios require Windows and KADRE_WIN32_INTEGRATION=1") {
        System.getProperty("os.name").startsWith("Windows") &&
            System.getenv("KADRE_WIN32_INTEGRATION") == "1"
    }
}

tasks.register<JavaExec>("win32WindowGeometry") {
    group = "verification"
    description = "Drives one Win32 window geometry scenario in a separate native process."

    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.graphiks.kadre.win32.Win32WindowGeometryDriverKt")
    args(win32GeometryScenario)
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    outputs.upToDateWhen { false }

    onlyIf("Win32 geometry scenarios require Windows and KADRE_WIN32_INTEGRATION=1") {
        System.getProperty("os.name").startsWith("Windows") &&
            System.getenv("KADRE_WIN32_INTEGRATION") == "1"
    }
}

tasks.register<JavaExec>("win32Fullscreen") {
    group = "verification"
    description = "Drives one Win32 fullscreen scenario in a separate native process."

    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.graphiks.kadre.win32.Win32FullscreenDriverKt")
    args(win32FullscreenScenario)
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    outputs.upToDateWhen { false }

    onlyIf("Win32 fullscreen scenarios require Windows and KADRE_WIN32_INTEGRATION=1") {
        System.getProperty("os.name").startsWith("Windows") &&
            System.getenv("KADRE_WIN32_INTEGRATION") == "1"
    }
}

tasks.register<JavaExec>("win32Displays") {
    group = "verification"
    description = "Drives one read-only Win32 display scenario in a separate native process."

    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.graphiks.kadre.win32.Win32DisplaysDriverKt")
    args(win32DisplaysScenario)
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    outputs.upToDateWhen { false }

    onlyIf("Win32 display scenarios require Windows and KADRE_WIN32_INTEGRATION=1") {
        System.getProperty("os.name").startsWith("Windows") &&
            System.getenv("KADRE_WIN32_INTEGRATION") == "1"
    }
}

tasks.register<JavaExec>("win32Keyboard") {
    group = "verification"
    description = "Drives posted Win32 keyboard messages, or explicitly authorized real AZERTY input, in a separate native process."

    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.graphiks.kadre.win32.Win32KeyboardDriverKt")
    args(win32KeyboardScenario)
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    outputs.upToDateWhen { false }

    onlyIf("Win32 keyboard scenarios require integration and azerty requires its native gate") {
        System.getProperty("os.name").startsWith("Windows") &&
            System.getenv("KADRE_WIN32_INTEGRATION") == "1" &&
            (win32KeyboardScenario != "azerty-layout" ||
                System.getenv("KADRE_WIN32_AZERTY_NATIVE") == "1")
    }
}

tasks.register<JavaExec>("win32Pointer") {
    group = "verification"
    description = "Drives posted Win32 pointer messages and capture in a separate native process."

    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.graphiks.kadre.win32.Win32PointerDriverKt")
    args(win32PointerScenario)
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    outputs.upToDateWhen { false }

    onlyIf("Win32 pointer scenarios require Windows and KADRE_WIN32_INTEGRATION=1") {
        System.getProperty("os.name").startsWith("Windows") &&
            System.getenv("KADRE_WIN32_INTEGRATION") == "1"
    }
}

tasks.register<JavaExec>("win32Cursor") {
    group = "verification"
    description = "Drives Win32 cursor state and explicitly authorized positioning in a separate native process."

    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.graphiks.kadre.win32.Win32CursorDriverKt")
    args(win32CursorScenario)
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    outputs.upToDateWhen { false }

    onlyIf("Win32 cursor scenarios require integration and positioning requires its native gate") {
        System.getProperty("os.name").startsWith("Windows") &&
            System.getenv("KADRE_WIN32_INTEGRATION") == "1" &&
            (win32CursorScenario != "cursor-position" ||
                System.getenv("KADRE_WIN32_CURSOR_POSITION_NATIVE") == "1")
    }
}

tasks.register<JavaExec>("win32PointerLock") {
    group = "verification"
    description = "Drives the explicitly authorized interactive Win32 pointer-lock scenario."

    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.graphiks.kadre.win32.Win32PointerLockDriverKt")
    args(win32PointerLockScenario)
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    outputs.upToDateWhen { false }

    onlyIf("Interactive pointer lock requires Windows and both explicit integration gates") {
        System.getProperty("os.name").startsWith("Windows") &&
            System.getenv("KADRE_WIN32_INTEGRATION") == "1" &&
            System.getenv("KADRE_WIN32_POINTER_LOCK_INTERACTIVE") == "1" &&
            (win32PointerLockScenario != "pointer-lock-cursor-reposition" ||
                System.getenv("KADRE_WIN32_CURSOR_POSITION_NATIVE") == "1")
    }
}

tasks.register<JavaExec>("win32ExclusivePresentation") {
    group = "verification"
    description = "Drives one owned hidden-HWND exclusive presentation scenario."

    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.graphiks.kadre.win32.Win32ExclusivePresentationDriverKt")
    args(win32ExclusivePresentationScenario)
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    outputs.upToDateWhen { false }

    onlyIf("Exclusive presentation scenarios require Windows and KADRE_WIN32_INTEGRATION=1") {
        System.getProperty("os.name").startsWith("Windows") &&
            System.getenv("KADRE_WIN32_INTEGRATION") == "1"
    }
}

tasks.register<JavaExec>("win32ExclusiveLifecycle") {
    group = "verification"
    description = "Drives one owned-HWND exclusive lifecycle scenario with fake display leases."

    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.graphiks.kadre.win32.Win32ExclusiveLifecycleDriverKt")
    args(win32ExclusiveLifecycleScenario)
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    outputs.upToDateWhen { false }

    onlyIf("Exclusive lifecycle scenarios require Windows and KADRE_WIN32_INTEGRATION=1") {
        System.getProperty("os.name").startsWith("Windows") &&
            System.getenv("KADRE_WIN32_INTEGRATION") == "1"
    }
}

tasks.register<JavaExec>("win32ExclusiveD3D12") {
    group = "verification"
    description = "Drives the explicitly authorized real D3D12 exclusive-fullscreen smoke scenario."

    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.graphiks.kadre.win32.Win32ExclusiveD3D12DriverKt")
    args(win32ExclusiveD3D12Scenario)
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    outputs.upToDateWhen { false }

    onlyIf("Real exclusive display-mode scenarios require Windows and both explicit native gates") {
        System.getProperty("os.name").startsWith("Windows") &&
            System.getenv("KADRE_WIN32_INTEGRATION") == "1" &&
            System.getenv("KADRE_WIN32_EXCLUSIVE_NATIVE") == "1"
    }
}

tasks.register<JavaExec>("win32SuspendResume") {
    group = "verification"
    description = "Drives one owned-HWND suspend/resume scenario with simulated cloaking."

    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.graphiks.kadre.win32.Win32SuspendResumeDriverKt")
    args(win32SuspendResumeScenario)
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    outputs.upToDateWhen { false }

    onlyIf("Suspend/resume scenarios require Windows and KADRE_WIN32_INTEGRATION=1") {
        System.getProperty("os.name").startsWith("Windows") &&
            System.getenv("KADRE_WIN32_INTEGRATION") == "1"
    }
}

tasks.register<JavaExec>("win32TextInput") {
    group = "verification"
    description = "Drives committed Win32 text and focus transitions in a separate native process."

    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.graphiks.kadre.win32.Win32TextInputDriverKt")
    args(win32TextInputScenario)
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    outputs.upToDateWhen { false }

    onlyIf("Win32 text scenarios require Windows and KADRE_WIN32_INTEGRATION=1") {
        System.getProperty("os.name").startsWith("Windows") &&
            System.getenv("KADRE_WIN32_INTEGRATION") == "1"
    }
}

tasks.register<JavaExec>("win32Gamepads") {
    group = "verification"
    description = "Drives one detached-event Win32 gamepad scenario in a separate native process."

    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.graphiks.kadre.win32.Win32GamepadDriverKt")
    args(win32GamepadScenario)
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    outputs.upToDateWhen { false }

    onlyIf("Win32 gamepad scenarios require Windows and KADRE_WIN32_INTEGRATION=1") {
        System.getProperty("os.name").startsWith("Windows") &&
            System.getenv("KADRE_WIN32_INTEGRATION") == "1"
    }
}

tasks.register<JavaExec>("win32Conformance") {
    group = "verification"
    description = "Drives one public Win32 consumer conformance scenario in a separate process."

    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.graphiks.kadre.win32.Win32ConformanceDriverKt")
    args(win32ConformanceScenario)
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    outputs.upToDateWhen { false }

    onlyIf("Win32 conformance scenarios require Windows and KADRE_WIN32_INTEGRATION=1") {
        System.getProperty("os.name").startsWith("Windows") &&
            System.getenv("KADRE_WIN32_INTEGRATION") == "1"
    }
}
