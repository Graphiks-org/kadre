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
