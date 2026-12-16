@file:OptIn(ExperimentalKotlinGradlePluginApi::class)

package ygdrasil.conventions

import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.KotlinPublicationFormat

plugins {
    id("com.vanniktech.maven.publish")
}

// Kotlin 2.5.0 publication format: every non-JVM, non-Android target ships inside a single
// XZ-compressed `.kar` archive attached to the root publication, instead of one directory of files
// per target. The format only exists for Kotlin Multiplatform projects, so this convention is the
// one every published module applies, KMP or plain JVM: only this block is multiplatform-specific.
plugins.withId("org.jetbrains.kotlin.multiplatform") {
    extensions.configure<KotlinMultiplatformExtension> {
        publishing {
            publicationFormat.set(KotlinPublicationFormat.KOTLIN_ARCHIVE)
        }
    }
}

group = "org.graphiks"
version = (project.findProperty("releaseVersion") as? String)
    ?.trim()
    ?.takeIf { it.isNotBlank() }
    ?: "1.0.0-SNAPSHOT"

val isPublishing = project.findProperty("signingInMemoryKey")?.toString()?.isNotBlank() == true
    || project.findProperty("signing.keyId")?.toString()?.isNotBlank() == true

mavenPublishing {
    if (isPublishing) {
        publishToMavenCentral()
        signAllPublications()
    }
    coordinates(group.toString(), project.name, version.toString())

    pom {
        // A searchable display name on Maven Central: `:kadre-appkit` publishes as "Kadre Appkit"
        // rather than the bare leaf name. Same derivation as the other Graphiks repositories.
        name.set(
            project.path.trim(':').split(':').joinToString(" ") { segment ->
                segment.replaceFirstChar { it.uppercaseChar() }
            }
        )
        description.set("Kadre multiplatform windowing contract and backends")
        url.set("https://github.com/Graphiks-org/kadre")

        licenses {
            license {
                name.set("MIT")
                url.set("https://opensource.org/license/MIT")
            }
        }

        developers {
            developer {
                id.set("graphiks-org")
                name.set("Graphiks.org")
            }
        }

        scm {
            connection.set("scm:git:https://github.com/Graphiks-org/kadre.git")
            developerConnection.set("scm:git:ssh://github.com/Graphiks-org/kadre.git")
            url.set("https://github.com/Graphiks-org/kadre")
        }
    }
}
