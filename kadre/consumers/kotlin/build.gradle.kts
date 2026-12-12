plugins {
    // À garder aligné sur `kotlin` dans `gradle/libs.versions.toml` du build principal.
    kotlin("jvm") version "2.4.10"
}

val kadreRepository = providers.gradleProperty("kadreRepository")
    .orNull
    ?: error("-PkadreRepository is required")
val kadreVersion = providers.gradleProperty("kadreVersion")
    .orNull
    ?: error("-PkadreVersion is required")

repositories {
    // Build autonome : il ne reçoit aucune dépendance `project(...)` et résout les
    // artefacts publiés vers le dépôt contractuel.
    maven { url = uri(kadreRepository) }
    mavenCentral()
}

dependencies {
    // Dépendances explicites : la transitivité POM à travers le dépôt contractuel ne
    // garantit pas la résolution des modules frères — le consumer les déclare lui-même.
    implementation("org.graphiks.kadre:kadre:$kadreVersion")
    implementation("org.graphiks.kadre:foundation-jvm:$kadreVersion")
    implementation("org.graphiks.kadre.internal:runtime-jvm:$kadreVersion")
    implementation("org.graphiks.kadre:desktop-jvm:$kadreVersion")
    testImplementation(kotlin("test"))
}

kotlin {
    jvmToolchain(25)
}
