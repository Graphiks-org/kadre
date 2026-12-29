package org.graphiks.kadre.win32

import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.graphiks.kadre.ButtonState
import org.graphiks.kadre.DeviceEvent
import org.graphiks.kadre.GamepadAxis
import org.graphiks.kadre.GamepadButton
import org.graphiks.kadre.GamepadId
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kffi.win32.managed.Win32XInputEvent

class Win32GamepadManagerTest {
    @Test
    fun initialSnapshotIsVisibleBeforeDrainAndEmitsOneCompleteOrderedBatch() {
        val opener = FakeWin32GamepadMonitorOpener(
            initialGamepads = listOf(fakeWin32Gamepad(identity = 99L)),
        )
        val wakes = synchronizedWakes()
        val manager = newManager(opener, wakes)

        assertEquals(1, opener.openCalls)
        assertEquals(1, wakes.size, "one initial native batch must produce one wake")
        val infos = manager.gamepads()
        assertEquals(1, infos.size)
        assertEquals(GamepadId(1), infos[0].id)
        assertEquals(null, infos[0].name)
        assertEquals(16, infos[0].buttonCount)
        assertEquals(6, infos[0].axisCount)

        val events = manager.drain()
        assertEquals(expectedNeutralSnapshot(GamepadId(1)), events)
        assertEquals(23, events.size)
        assertTrue(manager.drain().isEmpty())
        manager.close()
    }

    @Test
    fun duplicateConnectionAndPacketOnlyChangeAreSuppressed() {
        val gamepad = fakeWin32Gamepad(identity = 99L)
        val opener = FakeWin32GamepadMonitorOpener(initialGamepads = listOf(gamepad))
        val manager = newManager(opener)
        manager.gamepads()
        manager.drain()

        opener.emit(Win32XInputEvent.Connected(gamepad))
        opener.emit(
            Win32XInputEvent.Changed(
                fakeWin32Gamepad(identity = 99L, state = fakeWin32State(packetNumber = 2)),
            ),
        )

        assertTrue(manager.drain().isEmpty())
        assertEquals(1, manager.gamepads().size)
        manager.close()
    }

    @Test
    fun changesDiffPortableStateAndPreservePressReleasePairs() {
        val opener = FakeWin32GamepadMonitorOpener(
            initialGamepads = listOf(fakeWin32Gamepad(identity = 99L)),
        )
        val manager = newManager(opener)
        manager.gamepads()
        manager.drain()
        val id = GamepadId(1)

        opener.emit(
            Win32XInputEvent.Changed(
                fakeWin32Gamepad(
                    identity = 99L,
                    state = fakeWin32State(
                        packetNumber = 3,
                        buttons = 0x1000,
                        leftTrigger = 31,
                        thumbLX = 32_767,
                    ),
                ),
            ),
        )
        assertEquals(
            listOf(
                DeviceEvent.GamepadButtonChanged(id, GamepadButton.SOUTH, ButtonState.PRESSED),
                DeviceEvent.GamepadButtonChanged(
                    id,
                    GamepadButton.LEFT_TRIGGER,
                    ButtonState.PRESSED,
                ),
                DeviceEvent.GamepadAxisChanged(id, GamepadAxis.LEFT_STICK_X, 1.0),
                DeviceEvent.GamepadAxisChanged(id, GamepadAxis.LEFT_TRIGGER, 31 / 255.0),
            ),
            manager.drain(),
        )

        opener.emit(
            Win32XInputEvent.Changed(
                fakeWin32Gamepad(
                    identity = 99L,
                    state = fakeWin32State(
                        packetNumber = 4,
                        buttons = 0x1000,
                        leftTrigger = 31,
                        thumbLX = 32_767,
                    ),
                ),
            ),
        )
        assertTrue(manager.drain().isEmpty(), "identical portable values must be suppressed")

        opener.emit(
            Win32XInputEvent.Changed(
                fakeWin32Gamepad(identity = 99L, state = fakeWin32State(packetNumber = 5)),
            ),
        )
        assertEquals(
            listOf(
                DeviceEvent.GamepadButtonChanged(id, GamepadButton.SOUTH, ButtonState.RELEASED),
                DeviceEvent.GamepadButtonChanged(
                    id,
                    GamepadButton.LEFT_TRIGGER,
                    ButtonState.RELEASED,
                ),
                DeviceEvent.GamepadAxisChanged(id, GamepadAxis.LEFT_STICK_X, 0.0),
                DeviceEvent.GamepadAxisChanged(id, GamepadAxis.LEFT_TRIGGER, 0.0),
            ),
            manager.drain(),
        )
        manager.close()
    }

    @Test
    fun observedDisconnectAndReconnectRetireThePortableIdAndDropLateEvents() {
        val opener = FakeWin32GamepadMonitorOpener(
            initialGamepads = listOf(fakeWin32Gamepad(identity = 99L)),
        )
        val manager = newManager(opener)
        manager.gamepads()
        manager.drain()

        opener.emit(Win32XInputEvent.Disconnected(slot = 0, identity = 99L))
        assertEquals(
            listOf(DeviceEvent.GamepadDisconnected(GamepadId(1))),
            manager.drain(),
        )
        assertTrue(manager.gamepads().isEmpty())

        opener.emit(Win32XInputEvent.Disconnected(slot = 0, identity = 99L))
        opener.emit(Win32XInputEvent.Changed(fakeWin32Gamepad(identity = 99L)))
        assertTrue(manager.drain().isEmpty())

        opener.emit(
            Win32XInputEvent.Connected(
                fakeWin32Gamepad(
                    identity = 100L,
                    state = fakeWin32State(buttons = 0x1000),
                ),
            ),
        )
        val infos = manager.gamepads()
        assertEquals(GamepadId(2), infos.single().id)
        assertNotEquals(100L, infos.single().id.raw)
        val events = manager.drain()
        assertEquals(23, events.size)
        assertEquals(DeviceEvent.GamepadConnected(GamepadId(2)), events.first())
        assertEquals(
            DeviceEvent.GamepadButtonChanged(
                GamepadId(2),
                GamepadButton.SOUTH,
                ButtonState.PRESSED,
            ),
            events[1],
        )
        manager.close()
    }

    @Test
    fun invalidInitialObservationDoesNotConsumeAPortableId() {
        val opener = FakeWin32GamepadMonitorOpener(
            initialGamepads = listOf(
                fakeWin32Gamepad(
                    identity = 99L,
                    capabilities = fakeWin32Capabilities(type = 0, subType = 0),
                ),
            ),
        )
        val manager = newManager(opener)
        assertTrue(manager.gamepads().isEmpty())
        assertTrue(manager.drain().isEmpty())

        opener.emit(Win32XInputEvent.Connected(fakeWin32Gamepad(identity = 100L)))
        assertEquals(GamepadId(1), manager.gamepads().single().id)
        manager.close()
    }

    @Test
    fun workerCallbackOnlyEnqueuesAndWakesOutsideTheQueueLock() {
        val opener = FakeWin32GamepadMonitorOpener()
        val wakes = synchronizedWakes()
        val manager = newManager(opener, wakes)
        wakes.clear()

        val worker = Thread {
            opener.emit(Win32XInputEvent.Connected(fakeWin32Gamepad(identity = 99L)))
        }
        worker.name = "fake-win32-gamepad-worker"
        worker.start()
        worker.join()

        assertEquals(listOf("wake@fake-win32-gamepad-worker"), wakes)
        assertEquals(1, manager.gamepads().size)
        assertEquals(23, manager.drain().size)
        manager.close()
    }

    @Test
    fun observationFailuresAreRethrownOnceWithLaterFailuresSuppressed() {
        val opener = FakeWin32GamepadMonitorOpener()
        val wakes = synchronizedWakes()
        val manager = newManager(opener, wakes)
        wakes.clear()
        val primary = IllegalStateException("primary")
        val secondary = IllegalArgumentException("secondary")

        opener.fail(primary)
        opener.fail(secondary)

        assertEquals(2, wakes.size)
        val thrown = assertFailsWith<IllegalStateException> { manager.rethrowFailure() }
        assertSame(primary, thrown)
        assertEquals(listOf<Throwable>(secondary), thrown.suppressed.toList())
        manager.rethrowFailure()
        manager.close()
    }

    @Test
    fun constructionFailureClosesTheMonitorAndPreservesThePrimaryFailure() {
        val primary = IllegalStateException("open failed")
        val cleanup = IllegalArgumentException("close failed")
        lateinit var opener: FakeWin32GamepadMonitorOpener
        opener = FakeWin32GamepadMonitorOpener(beforeReturn = { opener.fail(primary) })
        opener.monitor.closeFailure = cleanup

        val thrown = assertFailsWith<IllegalStateException> { newManager(opener) }

        assertSame(primary, thrown)
        assertEquals(listOf<Throwable>(cleanup), thrown.suppressed.toList())
        assertEquals(1, opener.monitor.closeCalls.get())
    }

    @Test
    fun initialTimeoutClosesTheOpenedMonitor() {
        val opener = FakeWin32GamepadMonitorOpener(emitInitialSnapshot = false)

        val thrown = assertFailsWith<IllegalStateException> {
            newManager(opener, initialTimeoutMillis = 20L)
        }

        assertTrue(thrown.message.orEmpty().contains("initial snapshot"))
        assertEquals(1, opener.monitor.closeCalls.get())
    }

    @Test
    fun closeDropsPendingAndUndeliveredEventsWithoutSyntheticDisconnects() {
        val opener = FakeWin32GamepadMonitorOpener(
            initialGamepads = listOf(fakeWin32Gamepad(identity = 99L)),
        )
        val wakes = synchronizedWakes()
        val manager = newManager(opener, wakes)
        manager.gamepads()
        wakes.clear()

        manager.close()
        manager.close()

        assertEquals(1, opener.monitor.closeCalls.get())
        assertTrue(manager.gamepads().isEmpty())
        assertTrue(manager.drain().isEmpty())
        opener.emit(Win32XInputEvent.Connected(fakeWin32Gamepad(identity = 100L)))
        opener.fail(IllegalStateException("late"))
        assertTrue(wakes.isEmpty(), "post-close callbacks must not wake the loop")
        assertTrue(manager.drain().isEmpty())
    }

    @Test
    fun rumbleIsUnsupportedWhileActiveAndInvalidAfterClose() {
        val opener = FakeWin32GamepadMonitorOpener()
        val manager = newManager(opener)

        val active = manager.setRumble(GamepadId(1), left = 1.0, right = 1.0, durationMillis = 10L)
        assertTrue(active is RequestResult.Failure)
        assertTrue(active.error is RequestError.Unsupported)

        manager.close()
        val closed = manager.setRumble(GamepadId(1), left = 1.0, right = 1.0, durationMillis = 10L)
        assertTrue(closed is RequestResult.Failure)
        assertTrue(closed.error is RequestError.Invalid)
    }

    @Test
    fun loopThreadConfinementIsCheckedForEveryStateAccess() {
        val opener = FakeWin32GamepadMonitorOpener()
        var onLoopThread = true
        val manager = newManager(opener, isLoopThread = { onLoopThread })
        onLoopThread = false

        assertFailsWith<IllegalStateException> { manager.gamepads() }
        assertFailsWith<IllegalStateException> { manager.drain() }
        assertFailsWith<IllegalStateException> { manager.rethrowFailure() }
        assertFailsWith<IllegalStateException> { manager.close() }

        onLoopThread = true
        manager.close()
    }

    @Test
    fun startupCancellationClosesTheMonitorWithoutWaitingForTimeout() {
        val opener = FakeWin32GamepadMonitorOpener(emitInitialSnapshot = false)

        val thrown = assertFailsWith<IllegalStateException> {
            newManager(opener, isCancelled = { true })
        }

        assertTrue(thrown.message.orEmpty().contains("cancelled"))
        assertEquals(1, opener.monitor.closeCalls.get())
    }

    @Test
    fun duplicateFailureInstanceDoesNotSelfSuppressWhenRethrown() {
        val opener = FakeWin32GamepadMonitorOpener()
        val manager = newManager(opener)
        val primary = IllegalStateException("same instance")
        opener.fail(primary)
        opener.fail(primary)

        val thrown = assertFailsWith<IllegalStateException> { manager.rethrowFailure() }

        assertSame(primary, thrown)
        assertTrue(thrown.suppressed.isEmpty())
        manager.close()
    }

    @Test
    fun duplicateFailureInstanceDoesNotSkipMonitorClose() {
        val opener = FakeWin32GamepadMonitorOpener()
        val manager = newManager(opener)
        val primary = IllegalStateException("same instance")
        opener.fail(primary)
        opener.fail(primary)

        val thrown = assertFailsWith<IllegalStateException> { manager.close() }

        assertSame(primary, thrown)
        assertTrue(thrown.suppressed.isEmpty())
        assertEquals(1, opener.monitor.closeCalls.get())
        manager.close()
    }

    @Test
    fun constructionCloseWithTheSameFailureInstanceStillClosesTheMonitor() {
        val primary = IllegalStateException("same instance")
        lateinit var opener: FakeWin32GamepadMonitorOpener
        opener = FakeWin32GamepadMonitorOpener(beforeReturn = { opener.fail(primary) })
        opener.monitor.closeFailure = primary

        val thrown = assertFailsWith<IllegalStateException> { newManager(opener) }

        assertSame(primary, thrown)
        assertTrue(thrown.suppressed.isEmpty())
        assertEquals(1, opener.monitor.closeCalls.get())
    }

    private fun newManager(
        opener: FakeWin32GamepadMonitorOpener,
        wakes: MutableList<String> = synchronizedWakes(),
        initialTimeoutMillis: Long = 5_000L,
        isLoopThread: () -> Boolean = { true },
        isCancelled: () -> Boolean = { false },
    ): Win32GamepadManager = Win32GamepadManager(
        opener = opener.opener,
        onWakeUp = { wakes += "wake@${Thread.currentThread().name}" },
        isLoopThread = isLoopThread,
        isCancelled = isCancelled,
        initialTimeoutMillis = initialTimeoutMillis,
    )

    private fun synchronizedWakes(): MutableList<String> =
        Collections.synchronizedList(mutableListOf())

    private fun expectedNeutralSnapshot(id: GamepadId): List<DeviceEvent> = buildList {
        add(DeviceEvent.GamepadConnected(id))
        for (button in GamepadButton.entries) {
            if (button == GamepadButton.HOME) continue
            add(DeviceEvent.GamepadButtonChanged(id, button, ButtonState.RELEASED))
        }
        for (axis in GamepadAxis.entries) {
            add(DeviceEvent.GamepadAxisChanged(id, axis, 0.0))
        }
    }
}
