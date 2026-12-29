package org.graphiks.kadre.appkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import org.graphiks.kadre.Key
import org.graphiks.kadre.Modifiers
import org.graphiks.kadre.PhysicalKey
import org.graphiks.kadre.Scancode

class AppKitLogicalKeyLayoutsTest {
    @Test
    fun layoutChangePreservesPhysicalIdentityAndChangesLogicalKey() {
        val us = FakeLogicalLayout { translation("a") }
        val french = FakeLogicalLayout { translation("q") }
        val source = FakeLogicalLayoutSource("US", mapOf("US" to us, "French" to french))
        val mapper = AppKitLogicalKeyMapper(source)

        assertEquals(Key.Character('a'), mapper.logicalKey(0x00, Modifiers.NONE))
        source.sourceId = "French"
        mapper.beginTurn()

        assertEquals(Key.Character('q'), mapper.logicalKey(0x00, Modifiers.NONE))
        assertEquals(PhysicalKey.Named(Scancode.A), physicalKey(0x00))
        assertEquals(1, us.closeCount)
        assertEquals(0, french.closeCount)
        assertEquals(listOf<String?>("US", "French"), source.openedIds)
    }

    @Test
    fun identicalRepeatUsesTheMemoizedTranslation() {
        val layout = FakeLogicalLayout { translation("a") }
        val source = FakeLogicalLayoutSource("US", mapOf("US" to layout))
        val mapper = AppKitLogicalKeyMapper(source)

        repeat(10) {
            assertEquals(Key.Character('a'), mapper.logicalKey(0x00, Modifiers.NONE))
        }

        assertEquals(1, layout.requests.size)
        assertEquals(1, source.openCount)
    }

    @Test
    fun keyboardTypeIsSampledOncePerTurnRatherThanOncePerKey() {
        val layout = FakeLogicalLayout { translation("a") }
        val source = FakeLogicalLayoutSource("US", mapOf("US" to layout))
        val mapper = AppKitLogicalKeyMapper(source)

        repeat(10) { mapper.logicalKey(0x00, Modifiers.NONE) }
        assertEquals(1, source.keyboardTypeReads)

        mapper.beginTurn()
        mapper.logicalKey(0x00, Modifiers.NONE)

        assertEquals(2, source.keyboardTypeReads)
        assertEquals(1, layout.requests.size)
    }

    @Test
    fun sourceIdIsReadAtMostOncePerTurn() {
        val layout = FakeLogicalLayout { translation("a") }
        val source = FakeLogicalLayoutSource("US", mapOf("US" to layout))
        val mapper = AppKitLogicalKeyMapper(source)

        repeat(10) { mapper.logicalKey(0x00, Modifiers.NONE) }
        assertEquals(1, source.sourceIdReads)

        mapper.beginTurn()
        mapper.logicalKey(0x00, Modifiers.NONE)

        assertEquals(2, source.sourceIdReads)
        assertEquals(1, layout.requests.size)
        assertEquals(1, source.openCount)
    }

    @Test
    fun modifierChangeDoesNotReuseTheUnmodifiedTranslation() {
        val layout = FakeLogicalLayout { request ->
            translation(if (request.modifierBits == 0x02u) "A" else "a")
        }
        val source = FakeLogicalLayoutSource("US", mapOf("US" to layout))
        val mapper = AppKitLogicalKeyMapper(source)

        assertEquals(Key.Character('a'), mapper.logicalKey(0x00, Modifiers.NONE))
        assertEquals(
            Key.Character('A'),
            mapper.logicalKey(0x00, Modifiers(Modifiers.SHIFT)),
        )
        assertEquals(listOf(0u, 0x02u), layout.requests.map { it.modifierBits })
    }

    @Test
    fun keyboardTypeChangeDoesNotReuseTheOldTranslation() {
        val layout = FakeLogicalLayout { translation("a") }
        val source = FakeLogicalLayoutSource("US", mapOf("US" to layout))
        val mapper = AppKitLogicalKeyMapper(source)

        mapper.logicalKey(0x00, Modifiers.NONE)
        source.keyboardType = 41u
        mapper.beginTurn()
        mapper.logicalKey(0x00, Modifiers.NONE)

        assertEquals(listOf<UInt>(40u, 41u), layout.requests.map { it.keyboardType })
    }

    @Test
    fun missingLayoutReturnsNullWithoutTranslating() {
        val source = FakeLogicalLayoutSource("Missing", emptyMap())
        val mapper = AppKitLogicalKeyMapper(source)

        assertNull(mapper.logicalKey(0x00, Modifiers.NONE))
        assertEquals(1, source.openCount)
        assertEquals(0, source.translationCount)
    }

    @Test
    fun stableMissingLayoutIsNotReopenedUntilTheSourceChanges() {
        val available = FakeLogicalLayout { translation("a") }
        val source = FakeLogicalLayoutSource("Missing", mapOf("US" to available))
        val mapper = AppKitLogicalKeyMapper(source)

        assertNull(mapper.logicalKey(0x00, Modifiers.NONE))
        mapper.beginTurn()
        assertNull(mapper.logicalKey(0x00, Modifiers.NONE))
        mapper.beginTurn()
        assertNull(mapper.logicalKey(0x00, Modifiers.NONE))

        assertEquals(1, source.openCount)
        assertEquals(3, source.sourceIdReads)

        source.sourceId = "US"
        mapper.beginTurn()
        assertEquals(Key.Character('a'), mapper.logicalKey(0x00, Modifiers.NONE))
        assertEquals(2, source.openCount)
        assertEquals(4, source.sourceIdReads)
    }

    @Test
    fun failedTranslationIsUnidentifiedRatherThanNotAttempted() {
        val layout = FakeLogicalLayout { translation(null, status = -50) }
        val source = FakeLogicalLayoutSource("US", mapOf("US" to layout))
        val mapper = AppKitLogicalKeyMapper(source)

        assertEquals(Key.Unidentified, mapper.logicalKey(0x00, Modifiers.NONE))
    }

    @Test
    fun deadKeyProbeUsesTheStandaloneAccentAndRetainsNoState() {
        val layout = FakeLogicalLayout { request ->
            when {
                request.keyCode == 0x0E.toShort() && request.modifierBits == 0x08u && request.allowDeadKeys ->
                    translation("", deadKeyActive = true)
                request.keyCode == 0x0E.toShort() && request.modifierBits == 0x08u ->
                    translation("´")
                else -> translation("e")
            }
        }
        val source = FakeLogicalLayoutSource("US", mapOf("US" to layout))
        val mapper = AppKitLogicalKeyMapper(source)
        val option = Modifiers(Modifiers.ALT)

        assertEquals(Key.Dead('´'), mapper.logicalKey(0x0E, option))
        assertEquals(Key.Character('e'), mapper.logicalKey(0x0E, Modifiers.NONE))
        assertEquals(listOf(true, false, true), layout.requests.map { it.allowDeadKeys })
    }

    @Test
    fun deadKeyAccentIsNullWhenTheStandaloneAccentIsNotOneCharacter() {
        val layout = FakeLogicalLayout { request ->
            if (request.allowDeadKeys) translation("", deadKeyActive = true) else translation("😀")
        }
        val source = FakeLogicalLayoutSource("US", mapOf("US" to layout))
        val mapper = AppKitLogicalKeyMapper(source)

        assertEquals(Key.Dead(null), mapper.logicalKey(0x0E, Modifiers(Modifiers.ALT)))
    }

    @Test
    fun closeReleasesTheLayoutOnceAndRefusesLaterMapping() {
        val layout = FakeLogicalLayout { translation("a") }
        val source = FakeLogicalLayoutSource("US", mapOf("US" to layout))
        val mapper = AppKitLogicalKeyMapper(source)
        mapper.logicalKey(0x00, Modifiers.NONE)

        mapper.close()
        mapper.close()

        assertEquals(1, layout.closeCount)
        assertFailsWith<IllegalStateException> { mapper.logicalKey(0x00, Modifiers.NONE) }
    }

    @Test
    fun closeCanBeRetriedWithoutAllowingMoreTranslation() {
        val layout = FakeLogicalLayout { translation("a") }
        layout.closeFailures = 1
        val source = FakeLogicalLayoutSource("US", mapOf("US" to layout))
        val mapper = AppKitLogicalKeyMapper(source)
        mapper.logicalKey(0x00, Modifiers.NONE)

        assertFailsWith<IllegalStateException> { mapper.close() }
        assertFailsWith<IllegalStateException> { mapper.logicalKey(0x00, Modifiers.NONE) }
        mapper.close()
        mapper.close()

        assertEquals(2, layout.closeCount)
    }

    @Test
    fun everyIndependentDeadKeyProbeStartsWithDeadKeysAllowed() {
        val layout = FakeLogicalLayout { request ->
            if (request.allowDeadKeys) translation("", deadKeyActive = true) else translation("´")
        }
        val source = FakeLogicalLayoutSource("US", mapOf("US" to layout))
        val mapper = AppKitLogicalKeyMapper(source)

        mapper.logicalKey(0x0E, Modifiers(Modifiers.ALT))
        mapper.beginTurn()
        mapper.logicalKey(0x0F, Modifiers(Modifiers.ALT))

        assertEquals(listOf(true, false, true, false), layout.requests.map { it.allowDeadKeys })
    }
}

private class FakeLogicalLayout(
    private val handler: (AppKitLogicalTranslationRequest) -> AppKitLogicalTranslationResult,
) : AppKitLogicalLayout {
    val requests: MutableList<AppKitLogicalTranslationRequest> = mutableListOf()
    var closeCount: Int = 0
    var closeFailures: Int = 0

    override fun translate(request: AppKitLogicalTranslationRequest): AppKitLogicalTranslationResult {
        requests += request
        return handler(request)
    }

    override fun close() {
        closeCount++
        if (closeFailures > 0) {
            closeFailures--
            throw IllegalStateException("close failed")
        }
    }
}

private class FakeLogicalLayoutSource(
    var sourceId: String?,
    private val layouts: Map<String, FakeLogicalLayout>,
) : AppKitLogicalLayoutSource {
    var sourceIdReads: Int = 0
    var openCount: Int = 0
    var keyboardTypeReads: Int = 0
    var keyboardType: UInt = 40u
    val openedIds: MutableList<String?> = mutableListOf()
    val translationCount: Int get() = layouts.values.sumOf { it.requests.size }

    override fun currentSourceId(): String? {
        sourceIdReads++
        return sourceId
    }

    override fun openCurrentLayout(): AppKitLogicalLayout? {
        openCount++
        openedIds += sourceId
        return sourceId?.let(layouts::get)
    }

    override fun keyboardType(): UInt {
        keyboardTypeReads++
        return keyboardType
    }
}
