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
        // kffi publishes 1.0.0-SNAPSHOT from every merge on master; the release line is still 0.1.0.
        // Snapshots only, so a released coordinate never resolves from this repository.
        maven("https://central.sonatype.com/repository/maven-snapshots/") {
            mavenContent { snapshotsOnly() }
        }
    }
}

rootProject.name = "kadre-root"
include(":kadre")
include(":kadre-appkit")
include(":kadre-wayland")
include(":docs")

// The Wayland backend binds kffi's JVM facades directly. A composite build keeps the two checkouts
// in step without a publish round-trip per change; `kffiRoot` exists because a git worktree does not
// sit beside kffi the way the primary checkout does.
includeBuild(providers.gradleProperty("kffiRoot").getOrElse("../kffi"))

val releaseVersion = providers.gradleProperty("releaseVersion")
    .getOrElse("")
    .trim()
    .takeIf { it.isNotBlank() }
    ?: "1.0.0-SNAPSHOT"

class ProjectIdentityAction(private val releaseVersion: String) : Action<Project> {
    override fun execute(project: Project) {
        project.group = "org.graphiks"
        project.version = releaseVersion
    }
}

gradle.afterProject(ProjectIdentityAction(releaseVersion))
