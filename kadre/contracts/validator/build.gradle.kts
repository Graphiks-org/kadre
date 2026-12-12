plugins {
    kotlin("jvm")
    id("maven-publish")
}

group = "org.graphiks.kadre.contracts"

kotlin {
    jvmToolchain(25)
}

dependencies {
    testImplementation(kotlin("test"))
}
