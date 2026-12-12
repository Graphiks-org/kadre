plugins {
    java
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
    implementation("org.graphiks.kadre:kadre:$kadreVersion")
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}
