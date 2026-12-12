package org.graphiks.kadre.internal.runtime

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Aucun manager des domaines expérimentaux n'est compilé dans le runtime. Deux coutures
 * restent compilées mais inatteignables par construction : la saisie de texte (port du
 * runtime toujours `Unsupported`), le drag-and-drop (capability toujours `Unsupported`) et
 * les interactions (aucun backend n'annonce `handlerInteractions`).
 */
class RuntimeHasNoExperimentalDomainCodeTest {
    private val classes: List<String> = File(System.getProperty("kadre.runtime.classesDir"))
        .walkTopDown()
        .filter { it.extension == "class" }
        .map { it.nameWithoutExtension }
        .toList()

    @Test
    fun noExperimentalDomainManagerIsCompiled() {
        val forbidden = listOf(
            "RuntimeCaptureManager",
            "RuntimeCaptureSession",
            "RuntimeGamepadManager",
            "RawInputCoordinator",
        )
        assertEquals(emptyList(), classes.filter { name -> forbidden.any { name.startsWith(it) } })
    }
}
