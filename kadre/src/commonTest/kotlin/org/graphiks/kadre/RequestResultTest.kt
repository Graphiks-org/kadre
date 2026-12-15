package org.graphiks.kadre

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RequestResultTest {
    @Test
    fun successExposesItsValue() {
        val result: RequestResult<Int> = RequestResult.Success(42)

        assertTrue(result.isSuccess)
        assertEquals(42, result.getOrNull())
    }

    @Test
    fun failureKeepsTheTypedError() {
        val error = RequestError.Unsupported("pointer locking is not available")
        val result: RequestResult<Int> = RequestResult.Failure(error)

        assertFalse(result.isSuccess)
        assertNull(result.getOrNull())
        assertEquals(error, (result as RequestResult.Failure).error)
    }

    @Test
    fun getOrElseFallsBackOnlyOnFailure() {
        assertEquals(1, RequestResult.Success(1).getOrElse { 2 })
        assertEquals(2, RequestResult.Failure(RequestError.Invalid("no")).getOrElse { 2 })
    }

    @Test
    fun getOrThrowKeepsTheRequestError() {
        val failure = RequestResult.Failure(RequestError.Unsupported("nope"))

        val thrown = assertFailsWith<KadreRequestException> { failure.getOrThrow() }
        assertEquals("nope", thrown.error.message)
        assertEquals("nope", thrown.message)
    }
}
