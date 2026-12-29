@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import org.graphiks.kadre.Key
import org.graphiks.kadre.Modifiers
import org.graphiks.kffi.objc.CFRelease
import org.graphiks.kffi.objc.CGEventSourceCreate
import org.graphiks.kffi.objc.CGEventSourceGetKeyboardType
import org.graphiks.kffi.objc.CGEventSourceStateID
import org.graphiks.kffi.objc.managed.KeyboardDeadKeyState
import org.graphiks.kffi.objc.managed.KeyboardInputSources
import org.graphiks.kffi.objc.managed.KeyboardKeyAction
import org.graphiks.kffi.objc.managed.KeyboardModifierState
import org.graphiks.kffi.objc.managed.KeyboardTranslationRequest
import org.graphiks.kffi.objc.managed.UnicodeKeyboardLayout

internal data class AppKitLogicalTranslationRequest(
    val keyCode: Short,
    val modifierBits: UInt,
    val keyboardType: UInt,
    val allowDeadKeys: Boolean = true,
)

internal data class AppKitLogicalTranslationResult(
    val status: Int,
    val text: String?,
    val deadKeyActive: Boolean,
)

/** Kadre-owned seam over one open Unicode layout. It deliberately exposes no selection operation. */
internal interface AppKitLogicalLayout : AutoCloseable {
    fun translate(request: AppKitLogicalTranslationRequest): AppKitLogicalTranslationResult
}

internal interface AppKitLogicalLayoutSource {
    /** A change token for the current input source; the layout itself is opened layout-only. */
    fun currentSourceId(): String?
    fun openCurrentLayout(): AppKitLogicalLayout?
    fun keyboardType(): UInt
}

/** Production kffi adapter. Opening a layout never selects it or changes the user's input source. */
internal object KffiAppKitLogicalLayoutSource : AppKitLogicalLayoutSource {
    override fun currentSourceId(): String? = KeyboardInputSources.currentInputSource()?.id?.value

    override fun openCurrentLayout(): AppKitLogicalLayout? =
        KeyboardInputSources.currentKeyboardLayout()?.let(::KffiAppKitLogicalLayout)

    override fun keyboardType(): UInt {
        val source = CGEventSourceCreate(CGEventSourceStateID.kCGEventSourceStateCombinedSessionState)
        check(source != MemorySegment.NULL) { "CGEventSourceCreate returned null" }
        return try {
            CGEventSourceGetKeyboardType(source).toUInt()
        } finally {
            CFRelease(source)
        }
    }
}

private class KffiAppKitLogicalLayout(
    private val layout: UnicodeKeyboardLayout,
) : AppKitLogicalLayout {
    override fun translate(request: AppKitLogicalTranslationRequest): AppKitLogicalTranslationResult {
        val result = layout.translate(
            KeyboardTranslationRequest(
                virtualKeyCode = request.keyCode.toUShort(),
                action = KeyboardKeyAction.Down,
                modifierState = KeyboardModifierState(request.modifierBits),
                keyboardType = request.keyboardType,
                deadKeyState = KeyboardDeadKeyState.Initial,
                allowDeadKeys = request.allowDeadKeys,
            ),
        )
        return AppKitLogicalTranslationResult(
            status = result.status.rawValue,
            text = result.text,
            deadKeyActive = result.deadKeyState.isActive,
        )
    }

    override fun close() = layout.close()
}

/**
 * Owns at most one open layout for the event loop. The current source id and keyboard type are sampled
 * lazily at most once per turn; translations are memoized until the layout changes. A missing layout is
 * re-opened only when the source id changes. No dead-key state is retained: AppKit's text interpretation
 * remains the sole composition state machine.
 *
 * A null result means translation was not attempted because no Unicode layout is available.
 * [Key.Unidentified] means a layout was consulted but did not produce a representable key.
 */
internal class AppKitLogicalKeyMapper(
    private val source: AppKitLogicalLayoutSource,
) {
    private var layout: AppKitLogicalLayout? = null
    private var observedSourceId: String? = null
    private var layoutResolved: Boolean = false
    private var validatedThisTurn: Boolean = false
    private var turnKeyboardType: UInt? = null
    private var closeStarted: Boolean = false
    private var closed: Boolean = false
    private val cache: MutableMap<CacheKey, Key> = mutableMapOf()

    fun beginTurn() {
        validatedThisTurn = false
        turnKeyboardType = null
    }

    fun logicalKey(keyCode: Short, modifiers: Modifiers): Key? {
        check(!closeStarted) { "AppKit logical key mapper is closed" }
        if (!validatedThisTurn) {
            validatedThisTurn = true
            revalidateLayout()
        }
        val current = layout ?: return null
        val modifierBits = modifiers.appKitCarbonModifierBits()
        val keyboardType = turnKeyboardType ?: source.keyboardType().also { turnKeyboardType = it }
        val cacheKey = CacheKey(keyCode, modifierBits, keyboardType)
        cache[cacheKey]?.let { return it }

        val request = AppKitLogicalTranslationRequest(
            keyCode = keyCode,
            modifierBits = modifierBits,
            keyboardType = keyboardType,
        )
        val result = current.translate(request)
        val logical = if (result.status == 0 && result.deadKeyActive && result.text.isNullOrEmpty()) {
            val standalone = current.translate(request.copy(allowDeadKeys = false))
            Key.Dead(standalone.text?.singleOrNull())
        } else {
            appKitLogicalKey(keyCode, result)
        }
        cache[cacheKey] = logical
        return logical
    }

    /** Closes the owned layout on the AppKit main thread. A failed native close remains retryable. */
    fun close() {
        if (closed) return
        closeStarted = true
        val current = layout ?: run {
            cache.clear()
            closed = true
            return
        }
        current.close()
        layout = null
        cache.clear()
        closed = true
    }

    private fun revalidateLayout() {
        val sourceId = source.currentSourceId()
        if (sourceId == observedSourceId && layoutResolved) return
        val opened = if (sourceId == null) null else source.openCurrentLayout()
        replaceLayout(opened)
        observedSourceId = sourceId
        layoutResolved = true
    }

    private fun replaceLayout(opened: AppKitLogicalLayout?) {
        val previous = layout
        if (previous === opened) {
            cache.clear()
            return
        }
        try {
            previous?.close()
        } catch (error: Throwable) {
            if (opened != null) {
                try {
                    opened.close()
                } catch (cleanup: Throwable) {
                    error.addSuppressed(cleanup)
                }
            }
            throw error
        }
        layout = opened
        cache.clear()
    }

    private data class CacheKey(
        val keyCode: Short,
        val modifierBits: UInt,
        val keyboardType: UInt,
    )
}
