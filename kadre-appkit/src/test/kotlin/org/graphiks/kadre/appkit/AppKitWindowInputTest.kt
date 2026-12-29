@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.graphiks.kadre.ButtonState
import org.graphiks.kadre.Key
import org.graphiks.kadre.Modifiers
import org.graphiks.kadre.MouseButton
import org.graphiks.kadre.PhysicalKey
import org.graphiks.kadre.PhysicalPosition
import org.graphiks.kadre.Scancode
import org.graphiks.kadre.ScrollDelta
import org.graphiks.kadre.WindowEvent
import org.graphiks.kffi.objc.CGPoint
import org.graphiks.kffi.objc.CGSize
import org.graphiks.kffi.objc.NSEvent
import org.graphiks.kffi.objc.NSEventModifierFlags
import org.graphiks.kffi.objc.NSEventType
import org.graphiks.kffi.objc.NSPoint
import org.graphiks.kffi.objc.NSRect
import org.graphiks.kffi.objc.NSView

class AppKitWindowInputTest {
    @Test
    fun closeRequestsCoalesceOnlyUntilTheQueueIsDrained() {
        val input = AppKitWindowInput()

        input.requestClose()
        input.requestClose()
        assertEquals(listOf(WindowEvent.CloseRequested), input.drain())

        input.requestClose()
        assertEquals(listOf(WindowEvent.CloseRequested), input.drain())
        assertTrue(input.drain().isEmpty())
    }

    @Test
    fun duplicateFocusNotificationsAreCoalesced() {
        val input = AppKitWindowInput()

        input.onFocus(true)
        input.onFocus(true)
        input.onFocus(false)
        input.onFocus(false)

        assertEquals(
            listOf(WindowEvent.Focused(true), WindowEvent.Focused(false)),
            input.drain(),
        )
    }

    @Test
    fun closeDropsPendingEventsAndIgnoresLaterCallbacks() {
        val input = AppKitWindowInput()
        input.requestClose()
        input.onFocus(true)

        input.close()
        input.requestClose()
        input.onFocus(false)

        assertTrue(input.drain().isEmpty())
    }

    @Test
    fun aMoveBurstIsCoalescedToTheLatestPosition() {
        val input = AppKitWindowInput()

        for (index in 0 until 1_000) {
            input.send(NSEventType.NSEventTypeMouseMoved, x = index.toDouble(), y = 0.0)
        }

        val events = input.drain()
        assertEquals(1, events.size)
        assertEquals(WindowEvent.PointerMoved(PhysicalPosition(999, 100)), events.single())
    }

    @Test
    fun dragVariantsCoalesceWithMoves() {
        val input = AppKitWindowInput()
        val types = listOf(
            NSEventType.NSEventTypeMouseMoved,
            NSEventType.NSEventTypeLeftMouseDragged,
            NSEventType.NSEventTypeRightMouseDragged,
            NSEventType.NSEventTypeOtherMouseDragged,
        )

        types.forEachIndexed { index, type ->
            input.send(type, x = (index * 10).toDouble(), y = 0.0)
        }

        assertEquals(
            listOf(WindowEvent.PointerMoved(PhysicalPosition(30, 100))),
            input.drain(),
        )
    }

    @Test
    fun movesSeparatedByButtonsKeepOrderAndPosition() {
        val input = AppKitWindowInput()
        input.send(NSEventType.NSEventTypeMouseMoved, x = 10.0, y = 10.0)
        input.send(NSEventType.NSEventTypeMouseMoved, x = 20.0, y = 20.0)
        input.send(NSEventType.NSEventTypeLeftMouseDown, x = 20.0, y = 20.0)
        input.send(NSEventType.NSEventTypeMouseMoved, x = 30.0, y = 30.0)
        input.send(NSEventType.NSEventTypeMouseMoved, x = 40.0, y = 40.0)
        input.send(NSEventType.NSEventTypeLeftMouseUp, x = 40.0, y = 40.0)

        assertEquals(
            listOf(
                WindowEvent.PointerMoved(PhysicalPosition(20, 80)),
                WindowEvent.PointerButton(
                    MouseButton.LEFT,
                    ButtonState.PRESSED,
                    PhysicalPosition(20, 80),
                ),
                WindowEvent.PointerMoved(PhysicalPosition(40, 60)),
                WindowEvent.PointerButton(
                    MouseButton.LEFT,
                    ButtonState.RELEASED,
                    PhysicalPosition(40, 60),
                ),
            ),
            input.drain(),
        )
    }

    @Test
    fun movesSeparatedByScrollKeepOrderAndDeltasAreNotMerged() {
        val input = AppKitWindowInput()
        input.send(NSEventType.NSEventTypeMouseMoved, x = 10.0, y = 10.0)
        input.send(
            NSEventType.NSEventTypeScrollWheel,
            x = 15.0,
            y = 15.0,
            deltaX = 1.0,
            deltaY = 2.0,
        )
        input.send(NSEventType.NSEventTypeMouseMoved, x = 20.0, y = 20.0)
        input.send(NSEventType.NSEventTypeMouseMoved, x = 30.0, y = 30.0)
        input.send(
            NSEventType.NSEventTypeScrollWheel,
            x = 35.0,
            y = 35.0,
            deltaX = 3.0,
            deltaY = 4.0,
        )

        assertEquals(
            listOf(
                WindowEvent.PointerMoved(PhysicalPosition(10, 90)),
                WindowEvent.Scroll(
                    ScrollDelta.Lines(-1.0, -2.0),
                    PhysicalPosition(15, 85),
                ),
                WindowEvent.PointerMoved(PhysicalPosition(30, 70)),
                WindowEvent.Scroll(
                    ScrollDelta.Lines(-3.0, -4.0),
                    PhysicalPosition(35, 65),
                ),
            ),
            input.drain(),
        )
    }

    @Test
    fun theCoalescingWindowEndsAtDrain() {
        val input = AppKitWindowInput()
        input.send(NSEventType.NSEventTypeMouseMoved, x = 10.0, y = 10.0)
        assertEquals(
            listOf(WindowEvent.PointerMoved(PhysicalPosition(10, 90))),
            input.drain(),
        )

        input.send(NSEventType.NSEventTypeMouseMoved, x = 20.0, y = 20.0)
        input.send(NSEventType.NSEventTypeMouseMoved, x = 30.0, y = 30.0)

        assertEquals(
            listOf(WindowEvent.PointerMoved(PhysicalPosition(30, 70))),
            input.drain(),
        )
    }

    @Test
    fun windowLessNonScrollEventKeepsWindowCoordinatePath() {
        // Review I-3: AppKitEventPump reroutes only window-less SCROLL events, so only they carry
        // screen-space locations. A window-less non-scroll event must keep the window-coordinate
        // path instead of being converted through its absent window. With the fake view's bounds
        // (0,0,100,100) and scale 1, the window-coordinate location (37,42) maps to (37,58); the
        // screen-conversion branch would map it through a nil window to (0,100).
        val input = AppKitWindowInput()

        input.send(NSEventType.NSEventTypeMouseMoved, x = 37.0, y = 42.0, windowNumber = 0L)

        val events = input.drain()
        assertEquals(1, events.size)
        assertEquals(WindowEvent.PointerMoved(PhysicalPosition(37, 58)), events.single())
    }

    @Test
    fun commandQWithHostCallbackFiresItOnceAndKeepsKeyQWithoutLocalClose() {
        var callbackCount = 0
        val input = AppKitWindowInput(onCommandQ = { callbackCount++ }, logicalKey = US_LOGICAL_KEYS)

        input.send(
            NSEventType.NSEventTypeKeyDown,
            x = 0.0,
            y = 0.0,
            keyCode = COMMAND_Q_KEY,
            modifiers = NSEventModifierFlags.NSEventModifierFlagCommand,
        )

        assertEquals(1, callbackCount)
        val events = input.drain()
        val key = events.filterIsInstance<WindowEvent.Key>().single()
        assertEquals(PhysicalKey.Named(Scancode.Q), key.physical)
        assertEquals(ButtonState.PRESSED, key.state)
        assertTrue(key.modifiers.meta)
        assertTrue(events.none { it == WindowEvent.CloseRequested })
    }

    @Test
    fun commandQWithoutHostCallbackFallsBackToExactlyOneLocalCloseAfterKeyQ() {
        val input = AppKitWindowInput(logicalKey = US_LOGICAL_KEYS)

        input.send(
            NSEventType.NSEventTypeKeyDown,
            x = 0.0,
            y = 0.0,
            keyCode = COMMAND_Q_KEY,
            modifiers = NSEventModifierFlags.NSEventModifierFlagCommand,
        )

        val events = input.drain()
        assertEquals(2, events.size)
        assertTrue(events[0] is WindowEvent.Key)
        assertEquals(WindowEvent.CloseRequested, events[1])
    }

    @Test
    fun qWithoutCommandAndCommandWithAnotherKeyDoNotRequestClose() {
        var callbackCount = 0
        val input = AppKitWindowInput(onCommandQ = { callbackCount++ }, logicalKey = US_LOGICAL_KEYS)

        input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = COMMAND_Q_KEY)
        input.send(
            NSEventType.NSEventTypeKeyDown,
            x = 0.0,
            y = 0.0,
            keyCode = A_KEY,
            modifiers = NSEventModifierFlags.NSEventModifierFlagCommand,
        )

        assertEquals(0, callbackCount)
        assertTrue(input.drain().none { it == WindowEvent.CloseRequested })
    }

    @Test
    fun closeClearsTheHostCallbackEdgeAndCmdQBeforeCloseIsUnchanged() {
        var callbackCount = 0
        val input = AppKitWindowInput(onCommandQ = { callbackCount++ }, logicalKey = US_LOGICAL_KEYS)
        // Reflection on the internal field avoids adding a production test API; no GC is involved,
        // so the retention proof is deterministic.
        val callbackField = AppKitWindowInput::class.java.getDeclaredField("onCommandQ").apply {
            isAccessible = true
        }

        // Before close the host callback edge is present and Cmd-Q routes through it (unchanged).
        assertNotNull(callbackField.get(input))
        input.send(
            NSEventType.NSEventTypeKeyDown,
            x = 0.0,
            y = 0.0,
            keyCode = COMMAND_Q_KEY,
            modifiers = NSEventModifierFlags.NSEventModifierFlagCommand,
        )
        assertEquals(1, callbackCount)

        // After close the strong host back-reference is cleared, so a consumer retaining a closed
        // window cannot retain the host through window -> input -> callback -> host.
        input.close()
        assertNull(callbackField.get(input))

        // A closed input ignores further events, so the cleared edge is never invoked again.
        input.send(
            NSEventType.NSEventTypeKeyDown,
            x = 0.0,
            y = 0.0,
            keyCode = COMMAND_Q_KEY,
            modifiers = NSEventModifierFlags.NSEventModifierFlagCommand,
        )
        assertEquals(1, callbackCount)
    }

    @Test
    fun commandQUsesTheLogicalFrenchPositionAndPreservesTheRealEvent() {
        var callbackCount = 0
        val providerCalls = mutableListOf<Modifiers>()
        val input = AppKitWindowInput(
            onCommandQ = { callbackCount++ },
            logicalKey = { _, modifiers ->
                providerCalls += modifiers
                if (modifiers == Modifiers(Modifiers.META)) {
                    Key.Character('q')
                } else {
                    Key.Character('œ')
                }
            },
        )
        val realModifiers = NSEventModifierFlags.NSEventModifierFlagCommand +
            NSEventModifierFlags.NSEventModifierFlagOption

        input.send(
            NSEventType.NSEventTypeKeyDown,
            x = 0.0,
            y = 0.0,
            keyCode = A_KEY,
            modifiers = realModifiers,
        )

        assertEquals(1, callbackCount)
        val events = input.drain()
        val key = events.filterIsInstance<WindowEvent.Key>().single()
        assertEquals(Key.Character('œ'), key.logical)
        assertEquals(Modifiers(Modifiers.META or Modifiers.ALT), key.modifiers)
        assertEquals(
            listOf(Modifiers(Modifiers.META or Modifiers.ALT), Modifiers(Modifiers.META)),
            providerCalls,
        )
        assertEquals(1, events.size)
    }

    @Test
    fun commandQDoesNotCloseWhenThePhysicalQPositionProducesAnotherLogicalKey() {
        var callbackCount = 0
        val input = AppKitWindowInput(
            onCommandQ = { callbackCount++ },
            logicalKey = { _, _ -> Key.Character('a') },
        )

        input.send(
            NSEventType.NSEventTypeKeyDown,
            x = 0.0,
            y = 0.0,
            keyCode = COMMAND_Q_KEY,
            modifiers = NSEventModifierFlags.NSEventModifierFlagCommand,
        )

        assertEquals(0, callbackCount)
        assertTrue(input.drain().none { it == WindowEvent.CloseRequested })
    }

    @Test
    fun commandQDoesNotFallBackToThePhysicalQPositionWhenTranslationIsUnavailable() {
        listOf<Key?>(null, Key.Unidentified).forEach { logical ->
            var callbackCount = 0
            val input = AppKitWindowInput(
                onCommandQ = { callbackCount++ },
                logicalKey = { _, _ -> logical },
            )

            input.send(
                NSEventType.NSEventTypeKeyDown,
                x = 0.0,
                y = 0.0,
                keyCode = COMMAND_Q_KEY,
                modifiers = NSEventModifierFlags.NSEventModifierFlagCommand,
            )

            assertEquals(0, callbackCount, "logical=$logical")
            assertTrue(input.drain().none { it == WindowEvent.CloseRequested })
        }
    }

    @Test
    fun commandQIgnoresExtraModifiersOnlyForShortcutDetection() {
        val command = NSEventModifierFlags.NSEventModifierFlagCommand
        val cases = listOf(
            Modifiers(Modifiers.META) to command,
            Modifiers(Modifiers.META or Modifiers.SHIFT) to
                (command + NSEventModifierFlags.NSEventModifierFlagShift),
            Modifiers(Modifiers.META or Modifiers.ALT) to
                (command + NSEventModifierFlags.NSEventModifierFlagOption),
            Modifiers(Modifiers.META or Modifiers.CONTROL) to
                (command + NSEventModifierFlags.NSEventModifierFlagControl),
            Modifiers(Modifiers.META or Modifiers.CAPS_LOCK) to
                (command + NSEventModifierFlags.NSEventModifierFlagCapsLock),
        )

        cases.forEach { (expectedModifiers, flags) ->
            var callbackCount = 0
            val input = AppKitWindowInput(
                onCommandQ = { callbackCount++ },
                logicalKey = { _, modifiers ->
                    if (modifiers == Modifiers(Modifiers.META)) {
                        Key.Character('q')
                    } else {
                        Key.Character('x')
                    }
                },
            )

            input.send(
                NSEventType.NSEventTypeKeyDown,
                x = 0.0,
                y = 0.0,
                keyCode = A_KEY,
                modifiers = flags,
            )

            assertEquals(1, callbackCount, "modifiers=$expectedModifiers")
            val events = input.drain()
            val key = events.filterIsInstance<WindowEvent.Key>().single()
            assertEquals(expectedModifiers, key.modifiers)
            assertEquals(1, events.size)
        }
    }

    @Test
    fun keyDownInterpretsAfterThePhysicalKeyAndKeyUpDoesNotInterpret() {
        val input = AppKitWindowInput()
        val interpreted = mutableListOf<Short>()
        input.interpreter = { event ->
            interpreted += event.keyCode()
            // Simulates the synchronous insertText: callback interpretKeyEvents produces.
            input.onInsertText("a", TextRange(0L, 0L))
        }

        input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = A_KEY)
        input.send(NSEventType.NSEventTypeKeyUp, x = 0.0, y = 0.0, keyCode = A_KEY)

        assertEquals(listOf(A_KEY), interpreted)
        val events = input.drain()
        assertEquals(3, events.size)
        val press = events[0] as WindowEvent.Key
        assertEquals(ButtonState.PRESSED, press.state)
        assertEquals(WindowEvent.Text("a"), events[1])
        val release = events[2] as WindowEvent.Key
        assertEquals(ButtonState.RELEASED, release.state)
    }

    @Test
    fun commandKeyDownSkipsInterpretationAndCommandQKeepsExactlyOneClose() {
        var interpretations = 0
        val input = AppKitWindowInput(logicalKey = US_LOGICAL_KEYS)
        input.interpreter = {
            interpretations++
            input.onInsertText("a", TextRange(0L, 0L))
        }

        input.send(
            NSEventType.NSEventTypeKeyDown,
            x = 0.0,
            y = 0.0,
            keyCode = A_KEY,
            modifiers = NSEventModifierFlags.NSEventModifierFlagCommand,
        )
        input.send(
            NSEventType.NSEventTypeKeyDown,
            x = 0.0,
            y = 0.0,
            keyCode = COMMAND_Q_KEY,
            modifiers = NSEventModifierFlags.NSEventModifierFlagCommand,
        )

        assertEquals(0, interpretations)
        val events = input.drain()
        assertEquals(2, events.filterIsInstance<WindowEvent.Key>().size)
        assertEquals(1, events.count { it == WindowEvent.CloseRequested })
        assertTrue(events.none { it is WindowEvent.Text })
    }

    @Test
    fun repeatedIdenticalCommitsRemainTwoEvents() {
        val input = AppKitWindowInput()
        input.interpreter = { input.onInsertText("a", TextRange(0L, 0L)) }

        input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = A_KEY)
        input.send(NSEventType.NSEventTypeKeyUp, x = 0.0, y = 0.0, keyCode = A_KEY)
        input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = A_KEY)

        assertEquals(
            listOf(WindowEvent.Text("a"), WindowEvent.Text("a")),
            input.drain().filterIsInstance<WindowEvent.Text>(),
        )
    }

    @Test
    fun throwingInterpretationKeepsThePhysicalKeyAndRestoresState() {
        val input = AppKitWindowInput()
        input.interpreter = { throw IllegalStateException("interpretation failed") }

        val failure = assertFailsWith<IllegalStateException> {
            input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = A_KEY)
        }
        assertEquals("interpretation failed", failure.message)

        // The physical Key was preserved before interpretation ran.
        val events = input.drain()
        assertEquals(1, events.size)
        assertTrue(events[0] is WindowEvent.Key)

        // State stays coherent: the key still releases and a working interpreter commits after it.
        input.interpreter = { input.onInsertText("b", TextRange(0L, 0L)) }
        input.send(NSEventType.NSEventTypeKeyUp, x = 0.0, y = 0.0, keyCode = A_KEY)
        input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = A_KEY)

        val after = input.drain()
        assertEquals(3, after.size)
        assertEquals(WindowEvent.Text("b"), after[2])
        assertFalse(input.hasMarkedText())
    }

    @Test
    fun nestedInterpretationCallbacksKeepCompositionCoherent() {
        val input = AppKitWindowInput()
        input.interpreter = {
            // Simulates AppKit's synchronous callback sequence inside interpretKeyEvents: marked
            // text first, then the commit that replaces it.
            input.onSetMarkedText("x", TextRange(1L, 0L), TextRange(0L, 0L))
            assertTrue(input.hasMarkedText())
            input.onInsertText("y", TextRange(0L, 0L))
        }

        input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = A_KEY)

        val events = input.drain()
        assertEquals(listOf(WindowEvent.Text("y")), events.filterIsInstance<WindowEvent.Text>())
        assertFalse(input.hasMarkedText())
    }

    @Test
    fun newlineIsNotDuplicatedWhenInsertTextAndInsertNewlineBothOccur() {
        val input = AppKitWindowInput()
        input.interpreter = {
            input.onInsertText("\n", TextRange(0L, 0L))
            input.onDoCommand("insertNewline:")
        }

        input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = ENTER_KEY)

        assertEquals(
            listOf(WindowEvent.Text("\n")),
            input.drain().filterIsInstance<WindowEvent.Text>(),
        )
    }

    @Test
    fun keyDownAfterFocusLossSkipsInterpretationButKeepsThePhysicalKey() {
        var interpretations = 0
        val input = AppKitWindowInput()
        input.interpreter = {
            interpretations++
            input.onInsertText("a", TextRange(0L, 0L))
        }
        input.onFocus(true)
        input.onFocus(false)
        input.drain()

        input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = A_KEY)

        assertEquals(0, interpretations)
        val events = input.drain()
        assertEquals(1, events.filterIsInstance<WindowEvent.Key>().size)
        assertTrue(events.none { it is WindowEvent.Text })
    }

    @Test
    fun newlineFallbackEmitsOneTextWhenOnlyInsertNewlineArrives() {
        val input = AppKitWindowInput()
        // AppKit interprets Return as only doCommandBySelector("insertNewline:") with no
        // insertText: commit; the interpretation frame must still deliver one newline Text.
        input.interpreter = { input.onDoCommand("insertNewline:") }

        input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = ENTER_KEY)

        val events = input.drain()
        assertEquals(1, events.filterIsInstance<WindowEvent.Key>().size)
        assertEquals(listOf(WindowEvent.Text("\n")), events.filterIsInstance<WindowEvent.Text>())
    }

    @Test
    fun newlineFallbackDoesNotDuplicateWhenCommandPrecedesInsert() {
        val input = AppKitWindowInput()
        // Callback order B: the command arrives before the insertText: commit in the same frame.
        input.interpreter = {
            input.onDoCommand("insertNewline:")
            input.onInsertText("\n", TextRange(0L, 0L))
        }

        input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = ENTER_KEY)

        assertEquals(
            listOf(WindowEvent.Text("\n")),
            input.drain().filterIsInstance<WindowEvent.Text>(),
        )
    }

    @Test
    fun newlineCommandOutsideInterpretationEmitsNothing() {
        val input = AppKitWindowInput()

        input.onDoCommand("insertNewline:")

        assertTrue(input.drain().isEmpty())
    }

    @Test
    fun newlineFallbackIsSuppressedWhenFocusIsLostBeforeTheFrameEnds() {
        val input = AppKitWindowInput()
        input.onFocus(true)
        input.interpreter = {
            input.onDoCommand("insertNewline:")
            // Focus is lost after the command was recorded but before the frame ends.
            input.onFocus(false)
        }

        input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = ENTER_KEY)

        assertTrue(input.drain().none { it is WindowEvent.Text })
    }

    @Test
    fun newlineFallbackIsSuppressedWhenInterpretationThrows() {
        val input = AppKitWindowInput()
        input.interpreter = {
            input.onDoCommand("insertNewline:")
            throw IllegalStateException("interpretation failed")
        }

        assertFailsWith<IllegalStateException> {
            input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = ENTER_KEY)
        }

        // Exceptional completion emits no deferred newline; the physical Key is still preserved.
        val events = input.drain()
        assertEquals(1, events.filterIsInstance<WindowEvent.Key>().size)
        assertTrue(events.none { it is WindowEvent.Text })

        // The frame is clean afterwards: a later normal interpretation emits exactly one newline.
        input.interpreter = { input.onDoCommand("insertNewline:") }
        input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = ENTER_KEY)
        assertEquals(
            listOf(WindowEvent.Text("\n")),
            input.drain().filterIsInstance<WindowEvent.Text>(),
        )
    }

    @Test
    fun nestedFrameCommitSuppressesParentDeferredNewline() {
        val input = AppKitWindowInput()
        var depth = 0
        input.interpreter = {
            depth++
            if (depth == 1) {
                // Outer frame requests a newline, then triggers a nested interpretation whose
                // insertText commit must mark the parent committed.
                input.onDoCommand("insertNewline:")
                input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = A_KEY)
            } else {
                input.onInsertText("a", TextRange(0L, 0L))
            }
            depth--
        }

        input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = ENTER_KEY)

        assertEquals(
            listOf(WindowEvent.Text("a")),
            input.drain().filterIsInstance<WindowEvent.Text>(),
        )
    }

    @Test
    fun nestedFrameNewlineIntentEmitsOnceAtOutermostFrame() {
        val input = AppKitWindowInput()
        var depth = 0
        input.interpreter = {
            depth++
            if (depth == 1) {
                input.onDoCommand("insertNewline:")
                input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = ENTER_KEY)
            } else {
                // The inner frame only propagates intent; the outermost frame emits one newline.
                input.onDoCommand("insertNewline:")
            }
            depth--
        }

        input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = ENTER_KEY)

        assertEquals(
            listOf(WindowEvent.Text("\n")),
            input.drain().filterIsInstance<WindowEvent.Text>(),
        )
    }

    @Test
    fun outerCommitSuppressesNestedDeferredNewline() {
        val input = AppKitWindowInput()
        var depth = 0
        input.interpreter = {
            depth++
            try {
                if (depth == 1) {
                    input.onInsertText("a", TextRange(0L, 0L))
                    input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = A_KEY)
                } else {
                    input.onDoCommand("insertNewline:")
                }
            } finally {
                depth--
            }
        }

        input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = ENTER_KEY)

        assertEquals(
            listOf(WindowEvent.Text("a")),
            input.drain().filterIsInstance<WindowEvent.Text>(),
        )
    }

    @Test
    fun deepNestedNewlineIntentIsSuppressedByLaterOutermostCommit() {
        val input = AppKitWindowInput()
        var depth = 0
        var maximumDepth = 0
        input.interpreter = {
            depth++
            maximumDepth = maxOf(maximumDepth, depth)
            try {
                when (depth) {
                    1 -> {
                        input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = A_KEY)
                        input.onInsertText("a", TextRange(0L, 0L))
                    }
                    2 -> input.send(
                        NSEventType.NSEventTypeKeyDown,
                        x = 0.0,
                        y = 0.0,
                        keyCode = A_KEY,
                    )
                    else -> input.onDoCommand("insertNewline:")
                }
            } finally {
                depth--
            }
        }

        input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = ENTER_KEY)

        assertEquals(3, maximumDepth)
        assertEquals(
            listOf(WindowEvent.Text("a")),
            input.drain().filterIsInstance<WindowEvent.Text>(),
        )
    }

    @Test
    fun caughtInnerExceptionPropagatesImmediateCommitToOutermostFrame() {
        val input = AppKitWindowInput()
        var depth = 0
        var failure: IllegalStateException? = null
        input.interpreter = {
            depth++
            try {
                if (depth == 1) {
                    input.onDoCommand("insertNewline:")
                    try {
                        input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = A_KEY)
                    } catch (expected: IllegalStateException) {
                        failure = expected
                    }
                } else {
                    input.onInsertText("a", TextRange(0L, 0L))
                    input.onDoCommand("insertNewline:")
                    throw IllegalStateException("nested interpretation failed")
                }
            } finally {
                depth--
            }
        }

        input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = ENTER_KEY)

        assertEquals("nested interpretation failed", failure?.message)
        assertEquals(
            listOf(WindowEvent.Text("a")),
            input.drain().filterIsInstance<WindowEvent.Text>(),
        )
    }

    @Test
    fun caughtInnerExceptionDropsNewlineIntentAndLeavesCleanFrame() {
        val input = AppKitWindowInput()
        var depth = 0
        var failure: IllegalStateException? = null
        input.interpreter = {
            depth++
            try {
                if (depth == 1) {
                    try {
                        input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = A_KEY)
                    } catch (expected: IllegalStateException) {
                        failure = expected
                    }
                } else {
                    input.onDoCommand("insertNewline:")
                    throw IllegalStateException("nested interpretation failed")
                }
            } finally {
                depth--
            }
        }

        input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = ENTER_KEY)

        assertEquals("nested interpretation failed", failure?.message)
        assertTrue(input.drain().none { it is WindowEvent.Text })

        input.interpreter = { input.onDoCommand("insertNewline:") }
        input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = ENTER_KEY)
        assertEquals(
            listOf(WindowEvent.Text("\n")),
            input.drain().filterIsInstance<WindowEvent.Text>(),
        )
    }

    @Test
    fun nestedFrameExceptionEmitsNothingAndLeavesCleanState() {
        val input = AppKitWindowInput()
        var depth = 0
        input.interpreter = {
            depth++
            if (depth == 1) {
                input.onDoCommand("insertNewline:")
                input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = A_KEY)
            } else {
                throw IllegalStateException("nested interpretation failed")
            }
            depth--
        }

        assertFailsWith<IllegalStateException> {
            input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = ENTER_KEY)
        }

        // Neither frame emits a deferred newline on exceptional completion.
        assertTrue(input.drain().none { it is WindowEvent.Text })

        // The frame stack is clean: a later normal interpretation emits exactly one newline.
        input.interpreter = { input.onDoCommand("insertNewline:") }
        input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = ENTER_KEY)
        assertEquals(
            listOf(WindowEvent.Text("\n")),
            input.drain().filterIsInstance<WindowEvent.Text>(),
        )
    }

    @Test
    fun logicalMappingKeepsOneKeyPerTransitionAndOneCommittedText() {
        val input = AppKitWindowInput(logicalKey = { _, _ -> Key.Character('a') })
        input.interpreter = { input.onInsertText("a", TextRange(0L, 0L)) }

        input.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = A_KEY)
        input.send(NSEventType.NSEventTypeKeyUp, x = 0.0, y = 0.0, keyCode = A_KEY)

        val events = input.drain()
        val keys = events.filterIsInstance<WindowEvent.Key>()
        assertEquals(3, events.size)
        assertEquals(2, keys.size)
        assertEquals(listOf(Key.Character('a'), Key.Character('a')), keys.map { it.logical })
        assertEquals(WindowEvent.Text("a"), events[1])
        assertEquals(1, events.filterIsInstance<WindowEvent.Text>().size)
    }

    @Test
    fun commandKeyDownKeepsLogicalButSkipsInterpretation() {
        var interpretations = 0
        val input = AppKitWindowInput(logicalKey = { _, _ -> Key.Character('a') })
        input.interpreter = { interpretations++ }

        input.send(
            NSEventType.NSEventTypeKeyDown,
            x = 0.0,
            y = 0.0,
            keyCode = A_KEY,
            modifiers = NSEventModifierFlags.NSEventModifierFlagCommand,
        )

        val events = input.drain()
        val key = events.filterIsInstance<WindowEvent.Key>().single()
        assertEquals(Key.Character('a'), key.logical)
        assertEquals(0, interpretations)
        assertTrue(events.none { it is WindowEvent.Text })
    }

    @Test
    fun twoWindowsKeepIndependentPressTimeLogicalValues() {
        var current: Key? = Key.Character('a')
        val provider: AppKitLogicalKey = { _, _ -> current }
        val first = AppKitWindowInput(logicalKey = provider)
        val second = AppKitWindowInput(logicalKey = provider)

        first.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = A_KEY)
        current = Key.Character('q')
        second.send(NSEventType.NSEventTypeKeyDown, x = 0.0, y = 0.0, keyCode = A_KEY)
        first.send(NSEventType.NSEventTypeKeyUp, x = 0.0, y = 0.0, keyCode = A_KEY)
        second.send(NSEventType.NSEventTypeKeyUp, x = 0.0, y = 0.0, keyCode = A_KEY)

        assertEquals(
            listOf(Key.Character('a'), Key.Character('a')),
            first.drain().filterIsInstance<WindowEvent.Key>().map { it.logical },
        )
        assertEquals(
            listOf(Key.Character('q'), Key.Character('q')),
            second.drain().filterIsInstance<WindowEvent.Key>().map { it.logical },
        )
    }
}

private const val COMMAND_Q_KEY: Short = 12
private const val A_KEY: Short = 0
private const val ENTER_KEY: Short = 0x24

private val US_LOGICAL_KEYS: AppKitLogicalKey = { keyCode, _ ->
    if (keyCode == COMMAND_Q_KEY) Key.Character('q') else Key.Character('a')
}

private fun AppKitWindowInput.send(
    type: NSEventType,
    x: Double,
    y: Double,
    button: Long = 0L,
    deltaX: Double = 0.0,
    deltaY: Double = 0.0,
    windowNumber: Long = 1L,
    keyCode: Short = 0,
    modifiers: NSEventModifierFlags = NSEventModifierFlags(0L),
) {
    onEvent(
        FakeEvent(
            eventType = type,
            location = NSPoint(x, y),
            button = button,
            deltaX = deltaX,
            deltaY = deltaY,
            windowNumber = windowNumber,
            keyCode = keyCode,
            modifiers = modifiers,
        ),
        FakeView(),
        scale = 1.0,
    )
}

private class FakeEvent(
    private val eventType: NSEventType,
    private val location: NSPoint,
    private val button: Long,
    private val deltaX: Double,
    private val deltaY: Double,
    private val windowNumber: Long = 1L,
    private val keyCode: Short = 0,
    private val modifiers: NSEventModifierFlags = NSEventModifierFlags(0L),
) : NSEvent(MemorySegment.ofAddress(0x1000L)) {
    override fun type(): NSEventType = eventType

    override fun locationInWindow(): NSPoint = location

    override fun modifierFlags(): NSEventModifierFlags = modifiers

    override fun keyCode(): Short = keyCode

    override fun isARepeat(): Boolean = false

    // Defaults to a targeted event (window-space location); window-less events pass 0 and model
    // screen-space locations. Every selector production messages is overridden, so the bogus
    // fake pointer is never dereferenced.
    override fun windowNumber(): Long = windowNumber

    override fun buttonNumber(): Long = button

    override fun scrollingDeltaX(): Double = deltaX

    override fun scrollingDeltaY(): Double = deltaY

    override fun hasPreciseScrollingDeltas(): Boolean = false

    override fun isDirectionInvertedFromDevice(): Boolean = false
}

private class FakeView : NSView(MemorySegment.ofAddress(0x2000L)) {
    override fun convertPoint_fromView(point: NSPoint, view: MemorySegment): NSPoint = point

    // ABI-safe stand-in for a window-less event's absent window: messaging nil is defined AppKit
    // behavior (zero return), unlike messaging the bogus fake pointer, which would crash.
    override fun window(): MemorySegment = MemorySegment.NULL

    override fun bounds(): NSRect = NSRect(
        CGPoint(0.0, 0.0),
        CGSize(100.0, 100.0),
    )
}
