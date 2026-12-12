plugins {
    id("ygdrasil.conventions.kmp-library")
    id("ygdrasil.conventions.kmp-publish")
    id("ygdrasil.conventions.kmp-dokka")
    id("dev.opensavvy.dokka-mkdocs") version "0.6.3"
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(project(":kadre:foundation"))
        }
        jvmMain.dependencies {
            api(project(":kadre:platform:desktop"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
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

tasks.named("check") {
    dependsOn(":kadre:foundation:check", ":kadre:runtime:check", "validateKotlinConsumer", "validateJavaConsumer")
}

// Dépôt contractuel : les builds autonomes de `consumers/` compilent contre les artefacts
// publiés, jamais contre les projets.
val contractTestRepository = rootProject.layout.buildDirectory.dir("kadre-contract-repository")
val contractPublications = tasks.register("publishContractArtifacts") {
    dependsOn(":kadre:publishAllPublicationsToContractTestRepository")
    dependsOn(":kadre:foundation:publishAllPublicationsToContractTestRepository")
    dependsOn(":kadre:runtime:publishAllPublicationsToContractTestRepository")
    dependsOn(":kadre:platform:desktop:publishAllPublicationsToContractTestRepository")
    dependsOn(":kadre:backend:appkit:publishAllPublicationsToContractTestRepository")
    dependsOn(":kadre:backend:wayland:publishAllPublicationsToContractTestRepository")
    dependsOn(":kadre:backend:win32:publishAllPublicationsToContractTestRepository")
}

tasks.register<GradleBuild>("validateKotlinConsumer") {
    group = "verification"
    dependsOn(contractPublications)
    dir = file("consumers/kotlin")
    tasks = listOf("compileKotlin")
    startParameter.projectProperties = mapOf(
        "kadreRepository" to contractTestRepository.get().asFile.absolutePath,
        "kadreVersion" to project.version.toString(),
    )
}

tasks.register<GradleBuild>("validateJavaConsumer") {
    group = "verification"
    dependsOn(contractPublications)
    dir = file("consumers/java")
    tasks = listOf("compileJava")
    startParameter.projectProperties = mapOf(
        "kadreRepository" to contractTestRepository.get().asFile.absolutePath,
        "kadreVersion" to project.version.toString(),
    )
}

// Garde-fou d'hygiène : la production ne résout aucun instantané.
tasks.register("verifyResolvedDependencies") {
    group = "verification"
    doLast {
        val offenders = mutableListOf<String>()
        rootProject.allprojects.forEach { p ->
            p.configurations.filter { it.isCanBeResolved && it.name.endsWith("Classpath") }.forEach { c ->
                runCatching { c.incoming.resolutionResult.allComponents }.getOrNull()?.forEach { component ->
                    // Les projets de ce build portent la version par défaut du dépôt (1.0.0-SNAPSHOT) :
                    // seuls les modules externes sont concernés.
                    if (component.id is org.gradle.api.artifacts.component.ProjectComponentIdentifier) return@forEach
                    val m = component.moduleVersion
                    if (m != null && m.version.endsWith("-SNAPSHOT")) {
                        offenders += "${p.path} ${c.name} ${m.group}:${m.name}:${m.version}"
                    }
                }
            }
        }
        check(offenders.isEmpty()) { "Instantanés interdits :\n" + offenders.joinToString("\n") }
    }
}
tasks.named("check") { dependsOn("verifyResolvedDependencies") }
