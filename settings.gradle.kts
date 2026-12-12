import org.gradle.api.Action
import org.gradle.api.Project

pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "kadre-root"
include(":kadre")
include(":kadre:foundation")
include(":kadre:runtime")
include(":kadre:platform:desktop")
include(":kadre:backend:appkit")
include(":kadre:backend:wayland")
include(":kadre:backend:win32")
include(":kadre:contracts:validator")
include(":kadre:contracts:driver:wayland")
include(":kadre:contracts:driver:win32")
include(":docs")

val releaseVersion = providers.gradleProperty("releaseVersion")
    .getOrElse("")
    .trim()
    .takeIf { it.isNotBlank() }
    ?: "1.0.0-SNAPSHOT"

// Le groupe par défaut est posé avant l'évaluation : un module peut le fixer dans son
// script de build (runtime et backends internes, drivers de contrat).
gradle.beforeProject(
    Action<Project> {
        group = "org.graphiks.kadre"
        version = releaseVersion
    },
)
