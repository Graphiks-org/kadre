package org.graphiks.kadre.appkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.graphiks.kadre.ButtonState
import org.graphiks.kadre.DeviceEvent
import org.graphiks.kadre.GamepadAxis
import org.graphiks.kadre.GamepadButton
import org.graphiks.kadre.GamepadId
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult

/**
 * Fake-native manager tests: the queue, lifecycle, teardown and rumble contract, with no native
 * GameController call anywhere. The fakes model kffi accurately: controllers already connected when
 * the session opens are NOT delivered as lifecycle callbacks — they are enumerated through the
 * session's [AppKitGamepadNativeSession.controllers] snapshot — and only live notifications arrive
 * as callbacks.
 */
class AppKitGamepadManagerTest {

    @Test
    fun initialPadFromSessionSnapshotConnectsWithoutAnyLifecycleCallback() {
        val opener = FakeGamepadOpener()
        opener.initialGamepads = listOf(fullStandardFakePad(fakeNativeId("pad-1")))
        val manager = newManager(opener)

        // kffi emits no Connected callback for pads that were already connected at open time.
        assertEquals(0, opener.lifecycleCallbacks)

        // The manager enumerates the session snapshot: the pad is visible during onStart...
        val infos = manager.gamepads()
        assertEquals(1, infos.size)
        assertEquals(GamepadId(1), infos[0].id)
        assertEquals("Fake Pad", infos[0].name)
        assertEquals(17, infos[0].buttonCount)
        assertEquals(6, infos[0].axisCount)

        // ...and the first drain delivers Connected plus the complete neutral snapshot.
        val events = manager.drain()
        assertEquals(DeviceEvent.GamepadConnected(GamepadId(1)), events[0])
        assertEquals(1 + 17 + 6, events.size)
        manager.close()
    }

    @Test
    fun liveConnectReplayOfAnInitialPadIsDeduplicatedByNativeId() {
        val opener = FakeGamepadOpener()
        opener.initialGamepads = listOf(fullStandardFakePad(fakeNativeId("pad-1")))
        val manager = newManager(opener)
        val session = opener.sessions[0]

        // A live Connected for the same native id arrives on top of the enumerated snapshot.
        session.connect(fullStandardFakePad(fakeNativeId("pad-1")))

        assertEquals(1, manager.gamepads().size)
        val events = manager.drain()
        assertEquals(DeviceEvent.GamepadConnected(GamepadId(1)), events[0])
        assertEquals(1 + 17 + 6, events.size)
        assertEquals(1, session.observeCalls)
        manager.close()
    }

    @Test
    fun initialPadConnectsWithFullSnapshotAndInfoVisibleBeforeFirstDrain() {
        val opener = FakeGamepadOpener()
        opener.initialGamepads = listOf(fullStandardFakePad(fakeNativeId("pad-1")))
        val manager = newManager(opener)

        // During onStart, before any drain, the host already sees the pad and its recognized counts.
        val infos = manager.gamepads()
        assertEquals(1, infos.size)
        assertEquals(GamepadId(1), infos[0].id)
        assertEquals("Fake Pad", infos[0].name)
        assertEquals(17, infos[0].buttonCount)
        assertEquals(6, infos[0].axisCount)
        assertEquals(1, opener.sessions[0].observeCalls)

        // The first drain delivers Connected, then the complete neutral snapshot: 17 buttons in
        // enum order, then 6 axes in enum order. These are snapshot notifications, not transitions.
        val events = manager.drain()
        assertEquals(1 + 17 + 6, events.size)
        assertEquals(DeviceEvent.GamepadConnected(GamepadId(1)), events[0])
        GamepadButton.entries.forEachIndexed { index, button ->
            assertEquals(
                DeviceEvent.GamepadButtonChanged(GamepadId(1), button, ButtonState.RELEASED),
                events[1 + index],
                "button snapshot index $index",
            )
        }
        GamepadAxis.entries.forEachIndexed { index, axis ->
            assertEquals(
                DeviceEvent.GamepadAxisChanged(GamepadId(1), axis, 0.0),
                events[1 + 17 + index],
                "axis snapshot index $index",
            )
        }

        // The snapshot is delivered exactly once.
        assertEquals(emptyList(), manager.drain())
        assertEquals(1, manager.gamepads().size)
        manager.close()
    }

    @Test
    fun partialPadReportsOnlyRecognizedCounts() {
        val opener = FakeGamepadOpener()
        opener.initialGamepads = listOf(
            AppKitNativeGamepad(
                id = fakeNativeId("pad-1"),
                descriptor = AppKitNativeGamepadDescriptor("Partial", AppKitNativeGamepadProfile.STANDARD),
                initialInputs = listOf(
                    AppKitNativeInput.Button(setOf("Button A"), value = 0.0f, pressed = false),
                    AppKitNativeInput.Button(setOf("Mystery Button"), value = 0.0f, pressed = false),
                    AppKitNativeInput.DirectionPad(setOf("Left Thumbstick"), x = 0.0f, y = 0.0f),
                    AppKitNativeInput.Other(setOf("Button B"), analog = false),
                ),
            ),
        )
        val manager = newManager(opener)

        val infos = manager.gamepads()
        assertEquals(1, infos.size)
        assertEquals(1, infos[0].buttonCount)
        assertEquals(2, infos[0].axisCount)

        val events = manager.drain()
        assertEquals(1 + 1 + 2, events.size)
        assertEquals(DeviceEvent.GamepadConnected(GamepadId(1)), events[0])
        assertEquals(
            DeviceEvent.GamepadButtonChanged(GamepadId(1), GamepadButton.SOUTH, ButtonState.RELEASED),
            events[1],
        )
        assertEquals(
            DeviceEvent.GamepadAxisChanged(GamepadId(1), GamepadAxis.LEFT_STICK_X, 0.0),
            events[2],
        )
        assertEquals(
            DeviceEvent.GamepadAxisChanged(GamepadId(1), GamepadAxis.LEFT_STICK_Y, 0.0),
            events[3],
        )
        manager.close()
    }

    @Test
    fun nativeWorkerThreadOnlyEnqueuesAndWakes() {
        val opener = FakeGamepadOpener()
        val wakes = mutableListOf<String>()
        val manager = newManager(opener, wakes)
        val session = opener.sessions[0]

        val worker = Thread {
            session.connect(fullStandardFakePad(fakeNativeId("pad-1")))
        }
        worker.name = "fake-native-worker"
        worker.start()
        worker.join()

        // The native callback only appended and woke; it ran on the worker thread and delivered
        // nothing by itself. Delivery happens only when the loop thread drains.
        assertEquals(listOf("wake@fake-native-worker"), wakes)
        val events = manager.drain()
        assertEquals(DeviceEvent.GamepadConnected(GamepadId(1)), events[0])
        assertEquals(1 + 17 + 6, events.size)
        manager.close()
    }

    @Test
    fun everyEnqueuedEventWakesTheLoop() {
        val opener = FakeGamepadOpener()
        val wakes = mutableListOf<String>()
        val manager = newManager(opener, wakes)
        val session = opener.sessions[0]
        val id = fakeNativeId("pad-1")

        session.connect(fullStandardFakePad(id))
        manager.gamepads()
        manager.drain()
        session.observations.getValue(id).emit(AppKitNativeInput.Button(setOf("Button A"), 1.0f, true))
        session.disconnect(id)

        assertEquals(3, wakes.size)
        manager.close()
    }

    @Test
    fun wakeUpRunsOutsideTheManagerLock() {
        val opener = FakeGamepadOpener()
        val wakes = mutableListOf<String>()
        lateinit var manager: AppKitGamepadManager
        manager = AppKitGamepadManager(
            opener = opener,
            onWakeUp = {
                // If wakeUp ran while the manager lock was held, this drain on another thread
                // would deadlock against the native callback thread holding that lock.
                val drainer = Thread { manager.drain() }
                drainer.start()
                drainer.join(WAKE_DEADLOCK_TIMEOUT_MILLIS)
                wakes += if (drainer.isAlive) "deadlocked" else "woke"
            },
            namesProvider = { STANDARD_GAMEPAD_NAMES },
            isLoopThread = { true },
        )

        opener.sessions[0].connect(fullStandardFakePad(fakeNativeId("pad-1")))

        assertEquals(listOf("woke"), wakes)
        manager.close()
    }

    @Test
    fun fifoPreservesButtonPressReleasePairs() {
        val opener = FakeGamepadOpener()
        val manager = newManager(opener)
        val session = opener.sessions[0]
        val id = fakeNativeId("pad-1")
        session.connect(fullStandardFakePad(id))
        manager.gamepads()
        manager.drain()

        val observation = session.observations.getValue(id)
        observation.emit(AppKitNativeInput.Button(setOf("Button A"), value = 1.0f, pressed = true))
        observation.emit(AppKitNativeInput.Button(setOf("Button A"), value = 0.0f, pressed = false))

        assertEquals(
            listOf(
                DeviceEvent.GamepadButtonChanged(GamepadId(1), GamepadButton.SOUTH, ButtonState.PRESSED),
                DeviceEvent.GamepadButtonChanged(GamepadId(1), GamepadButton.SOUTH, ButtonState.RELEASED),
            ),
            manager.drain(),
        )
        manager.close()
    }

    @Test
    fun duplicateSamplesAreSuppressed() {
        val opener = FakeGamepadOpener()
        val manager = newManager(opener)
        val session = opener.sessions[0]
        val id = fakeNativeId("pad-1")
        session.connect(fullStandardFakePad(id))
        manager.gamepads()
        manager.drain()
        val observation = session.observations.getValue(id)

        observation.emit(AppKitNativeInput.Button(setOf("Button A"), value = 1.0f, pressed = true))
        observation.emit(AppKitNativeInput.Button(setOf("Button A"), value = 1.0f, pressed = true))
        observation.emit(AppKitNativeInput.DirectionPad(setOf("Left Thumbstick"), x = 0.5f, y = 0.0f))
        observation.emit(AppKitNativeInput.DirectionPad(setOf("Left Thumbstick"), x = 0.5f, y = 0.0f))
        // A sample equal to the current state is also a duplicate.
        observation.emit(AppKitNativeInput.Button(setOf("Button B"), value = 0.0f, pressed = false))

        assertEquals(
            listOf(
                DeviceEvent.GamepadButtonChanged(GamepadId(1), GamepadButton.SOUTH, ButtonState.PRESSED),
                DeviceEvent.GamepadAxisChanged(GamepadId(1), GamepadAxis.LEFT_STICK_X, 0.5),
            ),
            manager.drain(),
        )
        manager.close()
    }

    @Test
    fun unknownAndAmbiguousLiveInputsAreIgnoredWithoutChangingCounts() {
        val opener = FakeGamepadOpener()
        val manager = newManager(opener)
        val session = opener.sessions[0]
        val id = fakeNativeId("pad-1")
        session.connect(fullStandardFakePad(id))
        manager.gamepads()
        manager.drain()
        val observation = session.observations.getValue(id)

        observation.emit(AppKitNativeInput.Button(setOf("Mystery Button"), value = 1.0f, pressed = true))
        observation.emit(AppKitNativeInput.Button(setOf("Button A", "Button B"), value = 1.0f, pressed = true))
        observation.emit(AppKitNativeInput.Other(setOf("Button A"), analog = false))

        assertEquals(emptyList(), manager.drain())
        assertEquals(17, manager.gamepads()[0].buttonCount)
        assertEquals(6, manager.gamepads()[0].axisCount)
        manager.close()
    }

    @Test
    fun disconnectEmitsExactlyOneEventRemovesInfoClosesObservationAndDropsLateInput() {
        val opener = FakeGamepadOpener()
        val manager = newManager(opener)
        val session = opener.sessions[0]
        val id = fakeNativeId("pad-1")
        session.connect(fullStandardFakePad(id))
        manager.gamepads()
        manager.drain()
        val observation = session.observations.getValue(id)

        session.disconnect(id)

        assertEquals(listOf(DeviceEvent.GamepadDisconnected(GamepadId(1))), manager.drain())
        assertEquals(emptyList(), manager.gamepads())
        assertTrue(observation.closed)

        // An already-admitted late callback after disconnect is dropped.
        observation.emit(AppKitNativeInput.Button(setOf("Button A"), value = 1.0f, pressed = true))
        assertEquals(emptyList(), manager.drain())

        // A duplicate disconnect emits nothing further.
        session.disconnect(id)
        assertEquals(emptyList(), manager.drain())
        manager.close()
    }

    @Test
    fun reconnectGetsAFreshPortableIdAndAFreshSnapshot() {
        val opener = FakeGamepadOpener()
        val manager = newManager(opener)
        val session = opener.sessions[0]
        val id = fakeNativeId("pad-1")

        session.connect(fullStandardFakePad(id))
        manager.gamepads()
        manager.drain()
        session.disconnect(id)
        manager.drain()

        session.connect(fullStandardFakePad(id))
        val infos = manager.gamepads()
        assertEquals(1, infos.size)
        assertEquals(GamepadId(2), infos[0].id)

        val events = manager.drain()
        assertEquals(DeviceEvent.GamepadConnected(GamepadId(2)), events[0])
        assertEquals(1 + 17 + 6, events.size)
        manager.close()
    }

    @Test
    fun duplicateConnectIsIdempotent() {
        val opener = FakeGamepadOpener()
        val manager = newManager(opener)
        val session = opener.sessions[0]
        val id = fakeNativeId("pad-1")

        session.connect(fullStandardFakePad(id))
        session.connect(fullStandardFakePad(id))

        assertEquals(1, manager.gamepads().size)
        val events = manager.drain()
        assertEquals(1 + 17 + 6, events.size)
        assertEquals(DeviceEvent.GamepadConnected(GamepadId(1)), events[0])
        assertEquals(1, session.observeCalls)
        manager.close()
    }

    @Test
    fun closeDropsPendingEventsClosesObservationThenSessionAndIsIdempotent() {
        val opener = FakeGamepadOpener()
        val wakes = mutableListOf<String>()
        val manager = newManager(opener, wakes)
        val session = opener.sessions[0]
        val id = fakeNativeId("pad-1")
        session.connect(fullStandardFakePad(id))
        manager.gamepads()
        manager.drain()

        // A press is queued but never drained before teardown.
        session.observations.getValue(id).emit(
            AppKitNativeInput.Button(setOf("Button A"), value = 1.0f, pressed = true),
        )
        val wakesBeforeClose = wakes.size

        manager.close()

        // Observations close before the session; no synthetic disconnect is emitted; the pending
        // press is dropped.
        assertEquals(listOf("observation-close", "session-close"), session.journal)
        assertEquals(emptyList(), manager.drain())
        assertEquals(emptyList(), manager.gamepads())

        // Idempotent close changes nothing.
        manager.close()
        assertEquals(listOf("observation-close", "session-close"), session.journal)

        // Late native callbacks after close are dropped without waking.
        session.connect(fullStandardFakePad(fakeNativeId("pad-2")))
        session.disconnect(id)
        assertEquals(wakesBeforeClose, wakes.size)
        assertEquals(emptyList(), manager.drain())
        assertEquals(emptyList(), manager.gamepads())
    }

    @Test
    fun closeWithAnUnfoldedConnectDropsItWithoutInstallingAnObservation() {
        val opener = FakeGamepadOpener()
        opener.initialGamepads = listOf(fullStandardFakePad(fakeNativeId("pad-1")))
        val manager = newManager(opener)

        manager.close()

        assertEquals(listOf("session-close"), opener.sessions[0].journal)
        assertEquals(0, opener.sessions[0].observeCalls)
        assertEquals(emptyList(), manager.drain())
        assertEquals(emptyList(), manager.gamepads())
    }

    @Test
    fun padWithoutPhysicalInputObservationStillConnectsWithItsSnapshot() {
        val opener = FakeGamepadOpener()
        opener.observationAvailable = false
        opener.initialGamepads = listOf(fullStandardFakePad(fakeNativeId("pad-1")))
        val manager = newManager(opener)

        assertEquals(1, manager.gamepads().size)
        val events = manager.drain()
        assertEquals(DeviceEvent.GamepadConnected(GamepadId(1)), events[0])
        assertEquals(1 + 17 + 6, events.size)
        manager.close()
    }

    @Test
    fun rumbleIsUnsupportedWhileActiveAndInvalidAfterCloseWithoutNativeCalls() {
        val opener = FakeGamepadOpener()
        opener.initialGamepads = listOf(fullStandardFakePad(fakeNativeId("pad-1")))
        val manager = newManager(opener)
        manager.gamepads()
        manager.drain()
        val session = opener.sessions[0]
        val journalBefore = session.journal.toList()
        val observeCallsBefore = session.observeCalls

        val active = assertIs<RequestResult.Failure>(
            manager.setRumble(GamepadId(1), left = 0.5, right = 0.5, durationMillis = 100L),
        )
        assertTrue(active.error is RequestError.Unsupported)

        // The rumble request made no native call of any kind.
        assertEquals(journalBefore, session.journal)
        assertEquals(observeCallsBefore, session.observeCalls)

        manager.close()

        val closed = assertIs<RequestResult.Failure>(
            manager.setRumble(GamepadId(1), left = 0.5, right = 0.5, durationMillis = 100L),
        )
        assertTrue(closed.error is RequestError.Invalid)
    }

    @Test
    fun factoryGateOpensNoNativeFactoryBeforeMacOs13() {
        val opener = FakeGamepadOpener()
        val pre13 = AppKitKffiGamepadFactory(
            isMacOs13OrLater = { false },
            opener = opener,
            resolveNames = { STANDARD_GAMEPAD_NAMES },
        )
        assertNull(pre13.create { })
        assertEquals(0, opener.openCalls)

        val on13 = AppKitKffiGamepadFactory(
            isMacOs13OrLater = { true },
            opener = opener,
            resolveNames = { STANDARD_GAMEPAD_NAMES },
        )
        val manager = on13.create { }
        assertNotNull(manager)
        assertEquals(1, opener.openCalls)
        manager.close()
    }

    @Test
    fun gamepadsIsConfinedToTheLoopThread() {
        val opener = FakeGamepadOpener()
        val manager = AppKitGamepadManager(
            opener = opener,
            onWakeUp = {},
            namesProvider = { STANDARD_GAMEPAD_NAMES },
            isLoopThread = { false },
        )
        assertFailsWith<IllegalStateException> { manager.gamepads() }
        manager.close()
    }

    @Test
    fun namesProviderFailureClosesTheSessionAndDropsLateCallbacks() {
        val opener = FakeGamepadOpener(
            initialGamepads = listOf(fullStandardFakePad(fakeNativeId("pad-1"))),
        )
        val wakes = mutableListOf<String>()
        val failure = assertFailsWith<ExpectedGamepadFailure> {
            AppKitGamepadManager(
                opener = opener,
                onWakeUp = { wakes += "wake" },
                namesProvider = { throw ExpectedGamepadFailure("names") },
                isLoopThread = { true },
            )
        }
        assertEquals("names", failure.message)

        // The opened native session is closed before the constructor rethrows.
        val session = opener.sessions.single()
        assertEquals(listOf("session-close"), session.journal)

        // No orphaned late callback or wake after the failed construction.
        val wakesAtFailure = wakes.size
        session.connect(fullStandardFakePad(fakeNativeId("pad-2")))
        session.disconnect(fakeNativeId("pad-1"))
        assertEquals(wakesAtFailure, wakes.size)
    }

    @Test
    fun controllersFailureClosesTheSessionBeforeRethrowing() {
        val opener = FakeGamepadOpener(
            initialGamepads = listOf(fullStandardFakePad(fakeNativeId("pad-1"))),
        )
        opener.controllersFailure = ExpectedGamepadFailure("controllers")
        val failure = assertFailsWith<ExpectedGamepadFailure> {
            AppKitGamepadManager(
                opener = opener,
                onWakeUp = {},
                namesProvider = { STANDARD_GAMEPAD_NAMES },
                isLoopThread = { true },
            )
        }
        assertEquals("controllers", failure.message)
        assertEquals(listOf("session-close"), opener.sessions.single().journal)
    }

    @Test
    fun wakeUpFailureDuringInitialEnqueueClosesTheSession() {
        val opener = FakeGamepadOpener(
            initialGamepads = listOf(fullStandardFakePad(fakeNativeId("pad-1"))),
        )
        var wakeCalls = 0
        val failure = assertFailsWith<ExpectedGamepadFailure> {
            AppKitGamepadManager(
                opener = opener,
                onWakeUp = {
                    wakeCalls++
                    if (wakeCalls == 1) throw ExpectedGamepadFailure("wake")
                },
                namesProvider = { STANDARD_GAMEPAD_NAMES },
                isLoopThread = { true },
            )
        }
        assertEquals("wake", failure.message)
        assertEquals(listOf("session-close"), opener.sessions.single().journal)

        // Late callbacks after the failed construction are dropped before any further wake.
        opener.sessions.single().connect(fullStandardFakePad(fakeNativeId("pad-2")))
        assertEquals(1, wakeCalls)
    }

    @Test
    fun constructionFailurePreservesPrimaryAndSuppressesCloseFailure() {
        val opener = FakeGamepadOpener()
        val primary = ExpectedGamepadFailure("names")
        val closeFailure = ExpectedGamepadFailure("close")
        opener.sessionCloseFailure = closeFailure
        val failure = assertFailsWith<ExpectedGamepadFailure> {
            AppKitGamepadManager(
                opener = opener,
                onWakeUp = {},
                namesProvider = { throw primary },
                isLoopThread = { true },
            )
        }
        assertSame(primary, failure)
        assertEquals(listOf<Throwable>(closeFailure), failure.suppressedExceptions.toList())
        assertEquals(listOf("session-close"), opener.sessions.single().journal)
    }

    @Test
    fun observeInputFailureDegradesToSnapshotOnlyAndKeepsManagerUsable() {
        val opener = FakeGamepadOpener(
            initialGamepads = listOf(fullStandardFakePad(fakeNativeId("pad-1"))),
        )
        opener.observeFailure = ExpectedGamepadFailure("observe")
        val manager = newManager(opener)

        // The pad still connects with its complete snapshot; the fold does not throw.
        val infos = manager.gamepads()
        assertEquals(1, infos.size)
        assertEquals(17, infos[0].buttonCount)
        assertEquals(6, infos[0].axisCount)
        val events = manager.drain()
        assertEquals(DeviceEvent.GamepadConnected(GamepadId(1)), events[0])
        assertEquals(1 + 17 + 6, events.size)
        assertEquals(emptyList(), manager.drain())
        assertEquals(1, manager.gamepads().size)

        // The recorded failure surfaces at close as primary; the session still closes.
        val closeFailure = assertFailsWith<ExpectedGamepadFailure> { manager.close() }
        assertEquals("observe", closeFailure.message)
        assertEquals(listOf("session-close"), opener.sessions.single().journal)
    }

    @Test
    fun disconnectObservationCloseFailureStillDeliversExactlyOneDisconnect() {
        val opener = FakeGamepadOpener()
        val manager = newManager(opener)
        val session = opener.sessions.single()
        val padId = fakeNativeId("pad-1")
        session.connect(fullStandardFakePad(padId))
        manager.gamepads()
        manager.drain()
        val observation = session.observations.getValue(padId)
        observation.closeFailure = ExpectedGamepadFailure("observation-close")

        session.disconnect(padId)

        // The fold finishes and the owed event is delivered exactly once; the outbox is returned.
        assertEquals(listOf(DeviceEvent.GamepadDisconnected(GamepadId(1))), manager.drain())
        assertEquals(emptyList(), manager.gamepads())
        assertEquals(emptyList(), manager.drain())

        // Subsequent use remains sane: a reconnect gets a fresh id and a fresh snapshot.
        session.connect(fullStandardFakePad(padId))
        assertEquals(GamepadId(2), manager.gamepads().single().id)
        assertEquals(DeviceEvent.GamepadConnected(GamepadId(2)), manager.drain()[0])

        // The recorded close failure surfaces at close as primary; the session still closes.
        val closeFailure = assertFailsWith<ExpectedGamepadFailure> { manager.close() }
        assertEquals("observation-close", closeFailure.message)
        assertTrue(session.journal.contains("session-close"))
    }

    private fun newManager(
        opener: FakeGamepadOpener,
        wakes: MutableList<String> = mutableListOf(),
    ): AppKitGamepadManager = AppKitGamepadManager(
        opener = opener,
        onWakeUp = { wakes += "wake@${Thread.currentThread().name}" },
        namesProvider = { STANDARD_GAMEPAD_NAMES },
        isLoopThread = { true },
    )

    private companion object {
        const val WAKE_DEADLOCK_TIMEOUT_MILLIS: Long = 5000L
    }
}

private class ExpectedGamepadFailure(message: String) : IllegalStateException(message)
