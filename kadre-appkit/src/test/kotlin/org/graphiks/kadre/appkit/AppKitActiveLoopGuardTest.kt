package org.graphiks.kadre.appkit

import java.util.Collections
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AppKitActiveLoopGuardTest {
    @Test
    fun refusedAcquirePreservesOwnerAndReleasePermitsNewAcquire() {
        AppKitActiveLoopGuard.acquire()
        try {
            assertGuardRefusal()
            assertGuardRefusal()
        } finally {
            AppKitActiveLoopGuard.release()
        }

        AppKitActiveLoopGuard.acquire()
        try {
            assertGuardRefusal()
        } finally {
            AppKitActiveLoopGuard.release()
        }
    }

    @Test
    fun twoThreadsRacingAcquireHaveExactlyOneWinner() {
        val barrier = CyclicBarrier(3)
        val outcomes = Collections.synchronizedList(mutableListOf<Result<Unit>>())
        val threads = List(2) { index ->
            Thread {
                try {
                    barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    outcomes += runCatching { AppKitActiveLoopGuard.acquire() }
                } catch (error: Throwable) {
                    outcomes += Result.failure<Unit>(error)
                }
            }.apply {
                name = "appkit-active-loop-guard-race-$index"
                isDaemon = true
                start()
            }
        }

        try {
            barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            threads.forEach { it.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS)) }
            assertTrue(threads.none { it.isAlive }, "a racing thread did not finish within the bound")

            val snapshot = synchronized(outcomes) { outcomes.toList() }
            assertEquals(2, snapshot.size, "both racers must report an outcome: $snapshot")
            assertEquals(1, snapshot.count { it.isSuccess }, "expected exactly one winner: $snapshot")
            val failures = snapshot.mapNotNull { it.exceptionOrNull() }
            assertEquals(1, failures.size, "expected exactly one refusal: $snapshot")
            assertTrue(failures.single() is IllegalStateException, "unexpected refusal: $snapshot")
            assertEquals(EXPECTED_MESSAGE, failures.single().message)
        } finally {
            threads.forEach { it.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS)) }
            AppKitActiveLoopGuard.release()
        }
    }

    @Test
    fun releasePermitsSequentialAcquireReleaseCycles() {
        try {
            repeat(3) {
                AppKitActiveLoopGuard.acquire()
                try {
                    assertGuardRefusal()
                } finally {
                    AppKitActiveLoopGuard.release()
                }
            }
        } finally {
            AppKitActiveLoopGuard.release()
        }
    }

    private fun assertGuardRefusal() {
        val failure = assertFailsWith<IllegalStateException> { AppKitActiveLoopGuard.acquire() }
        assertEquals(EXPECTED_MESSAGE, failure.message)
    }

    private companion object {
        const val EXPECTED_MESSAGE = "an AppKit event loop is already active in this process"
        const val TIMEOUT_SECONDS: Long = 5L
    }
}
