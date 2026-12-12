package org.graphiks.kadre

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

private val MARKER = "@ExperimentalKadreApi"
private val DECLARATION = Regex(
    "^(?:@\\w+(?:\\([^)]*\\))?\\s+)*public " +
        "(?:data |sealed |enum |value |fun |abstract |open |inner |annotation )*?" +
        "(?:class|interface|object) (\\w+)",
)
private val MODIFIERS =
    "(?:(?:const|lateinit|inline|suspend|operator|infix|tailrec|external|expect|actual|open|abstract)\\s+)*"
private val MEMBER = Regex("^\\s*(?:@\\w+(?:\\([^)]*\\))?\\s+)*public\\s+$MODIFIERS(?:val|var|fun)\\s+(\\w+)")
private val WORD = Regex("\\b(\\w+)\\b")

/** Un fichier source : ses déclarations de premier niveau et ses membres publics. */
private class SourceFile(val file: File) {
    private val lines: List<String> = file.readLines()
    private val packageName: String = lines.first { it.startsWith("package ") }.removePrefix("package ").trim()

    /** Nom pleinement qualifié de chaque déclaration de premier niveau, avec son numéro de ligne. */
    val declarations: List<Pair<String, Int>> = lines.withIndex().mapNotNull { (index, line) ->
        DECLARATION.find(line)?.groupValues?.get(1)?.let { "$packageName.$it" to index }
    }

    fun declaresAnyOf(names: Set<String>): Boolean = declarations.any { it.first in names }

    /** Le marqueur est sur la ligne, ou sur une annotation placée juste au-dessus. */
    fun marked(lineIndex: Int): Boolean {
        if (lines[lineIndex].contains(MARKER)) return true
        var index = lineIndex - 1
        while (index >= 0 && lines[index].trim().startsWith("@")) {
            if (lines[index].contains(MARKER)) return true
            index--
        }
        return false
    }

    /**
     * Membres publics non `override` d'une déclaration noyau, dont la signature cite une
     * déclaration expérimentale, sans marqueur. Les membres d'une classe expérimentale n'ont
     * pas à le porter : la classe le porte déjà.
     */
    fun unmarkedMembersTypedWith(simpleNames: Set<String>, core: Set<String>): List<String> {
        val result = mutableListOf<String>()
        var owner: String? = null
        for ((index, line) in lines.withIndex()) {
            if (line.isNotEmpty() && line[0] != ' ') {
                val declaration = DECLARATION.find(line)
                if (declaration != null) {
                    owner = "$packageName.${declaration.groupValues[1]}"
                } else if (!line.startsWith("@")) {
                    owner = null
                }
                continue
            }
            if (owner !in core || MEMBER.find(line) == null || line.contains(" override ")) continue
            val signatureWords = WORD.findAll(signatureFrom(index)).map { it.groupValues[1] }.toSet()
            if (signatureWords.any { it in simpleNames } && !marked(index)) {
                result += "${file.name}:${index + 1}: ${line.trim()}"
            }
        }
        return result
    }

    /** La ligne de déclaration et sa continuation, jusqu'à la fermeture des parenthèses. */
    private fun signatureFrom(index: Int): String {
        val builder = StringBuilder(lines[index])
        var depth = lines[index].count { it == '(' } - lines[index].count { it == ')' }
        var cursor = index
        while (depth > 0 && cursor + 1 < lines.size && cursor - index < 8) {
            cursor++
            builder.append(' ').append(lines[cursor])
            depth += lines[cursor].count { it == '(' } - lines[cursor].count { it == ')' }
        }
        return builder.toString()
    }
}

/**
 * Vérifie le marquage de l'API sur les sources de `foundation`.
 *
 * - Chaque déclaration expérimentale porte `@ExperimentalKadreApi`.
 * - Aucune déclaration noyau ne le porte.
 * - Tout membre public non `override`, déclaré dans un fichier noyau et dont la
 *   signature cite une déclaration expérimentale, porte le marqueur.
 *
 * Le dump ABI ne montre pas les annotations : ce test en est la preuve.
 */
class ExperimentalApiMarkersTest {
    private val sourceRoot = File(System.getProperty("kadre.foundation.sourceRoot"))
    private val experimental: Set<String> = names("experimental-declarations.txt")
    private val core: Set<String> = names("core-declarations.txt")
    private val experimentalSimpleNames: Set<String> = experimental.map { it.substringAfterLast('.') }.toSet()
    private val sources: List<SourceFile> = sourceRoot.walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .sortedBy { it.path }
        .map { SourceFile(it) }
        .toList()

    @Test
    fun experimentalDeclarationsCarryTheMarker() {
        val locations = index()
        val unmarked = experimental.filterNot { name ->
            locations[name]?.let { (file, line) -> sources[file].marked(line) } ?: false
        }
        assertEquals(emptyList(), unmarked, "Déclarations expérimentales sans marqueur")
    }

    @Test
    fun coreDeclarationsDoNotCarryTheMarker() {
        val locations = index()
        val marked = core.filter { name ->
            locations[name]?.let { (file, line) -> sources[file].marked(line) } ?: false
        }
        assertEquals(emptyList(), marked, "Déclarations noyau qui portent le marqueur")
    }

    @Test
    fun everyTopLevelDeclarationIsClassified() {
        val found = index().keys
        assertEquals(emptySet(), found - experimental - core, "Déclarations non classées")
        assertEquals(emptySet(), experimental + core - found, "Déclarations listées introuvables")
        assertEquals(121, experimental.size)
        assertEquals(170, core.size)
    }

    @Test
    fun membersTypedWithAnExperimentalDeclarationCarryTheMarker() {
        val unmarked = sources.filter { it.declaresAnyOf(core) }
            .flatMap { it.unmarkedMembersTypedWith(experimentalSimpleNames, core) }
        assertEquals(
            emptyList(),
            unmarked,
            "Membres noyau dont la signature cite une déclaration expérimentale, sans marqueur",
        )
    }

    private fun index(): Map<String, Pair<Int, Int>> = buildMap {
        sources.forEachIndexed { fileIndex, file ->
            file.declarations.forEach { (name, lineIndex) -> put(name, fileIndex to lineIndex) }
        }
    }

    private fun names(resource: String): Set<String> = checkNotNull(javaClass.getResourceAsStream("/$resource"))
        .bufferedReader()
        .readLines()
        .filter { it.isNotBlank() }
        .toSet()
}
