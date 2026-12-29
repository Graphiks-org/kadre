package org.graphiks.kadre.appkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AppKitGamepadNativeTest {
    @Test
    fun successfulObservationIsReturnedByProductionSession() {
        val observation = TestObservation()
        val fixture = SessionFixture(Result.success(observation))

        assertSame(observation, fixture.session.observeInput(padId) {})
        assertEquals(1, fixture.observeCalls)
        assertEquals(NATIVE_ID, fixture.lastNativeId)
    }

    @Test
    fun unavailableObservationReturnsNull() {
        val fixture = SessionFixture(
            Result.failure(UnsupportedOperationException("unavailable")),
        )

        assertNull(fixture.session.observeInput(padId) {})
    }

    @Test
    fun closedMonitorFailureIsPropagated() {
        val failure = IllegalStateException("closed")
        val fixture = SessionFixture(Result.failure(failure))

        val thrown = assertFailsWith<IllegalStateException> {
            fixture.session.observeInput(padId) {}
        }

        assertSame(failure, thrown)
    }

    @Test
    fun missingControllerDuringDisconnectReturnsNull() {
        val fixture = SessionFixture(
            Result.failure(IllegalArgumentException("disconnected")),
        )

        assertNull(fixture.session.observeInput(padId) {})
    }

    @Test
    fun unmappedControllerDoesNotCallNativeObserver() {
        val fixture = SessionFixture(
            Result.success(TestObservation()),
            nativeIdFor = { null },
        )

        assertNull(fixture.session.observeInput(padId) {})
        assertEquals(0, fixture.observeCalls)
    }

    @Test
    fun closeDelegatesToNativeSession() {
        val fixture = SessionFixture(Result.success(TestObservation()))

        fixture.session.close()

        assertTrue(fixture.closed)
    }

    private val padId = fakeNativeId("pad-1")

    private class SessionFixture(
        result: Result<AppKitNativeInputObservation>,
        nativeIdFor: (AppKitGamepadNativeId) -> String? = { NATIVE_ID },
    ) {
        var observeCalls = 0
        var lastNativeId: String? = null
        var closed = false

        val session = KffiAppKitGamepadNativeSession(
            controllersSnapshot = { emptyList() },
            nativeIdFor = nativeIdFor,
            observePhysicalInput = { _, nativeId, _ ->
                observeCalls++
                lastNativeId = nativeId
                result
            },
            closeSession = { closed = true },
        )
    }

    private class TestObservation : AppKitNativeInputObservation {
        override fun close() = Unit
    }

    private companion object {
        const val NATIVE_ID = "native-1"
    }
}
