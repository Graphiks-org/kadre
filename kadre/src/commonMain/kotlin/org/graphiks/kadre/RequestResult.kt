package org.graphiks.kadre

/**
 * Why a request could not be honoured.
 *
 * The contract is deliberately explicit: a capability that the platform cannot provide at all is
 * reported by an absent capability (a `null` property on [Window]), while a capability that exists
 * but fails for this particular call is reported by a [RequestError].
 */
public sealed interface RequestError {
    public val message: String

    /** The operation is not provided by this platform or backend. Never a transient condition. */
    public data class Unsupported(override val message: String) : RequestError

    /** The request itself was malformed, out of range, or violates the window state. */
    public data class Invalid(override val message: String) : RequestError

    /** The platform rejected the request; [code] is its native error code, when it has one. */
    public data class Platform(public val code: Long, override val message: String) : RequestError
}

/** Outcome of an operation that can fail without being a programming error. */
public sealed interface RequestResult<out T> {
    public data class Success<T>(public val value: T) : RequestResult<T>

    public data class Failure(public val error: RequestError) : RequestResult<Nothing>

    public val isSuccess: Boolean get() = this is Success

    public fun getOrNull(): T? = when (this) {
        is Success -> value
        is Failure -> null
    }
}

/** The value, or [fallback] when this result is a failure. */
public fun <T> RequestResult<T>.getOrElse(fallback: () -> T): T = when (this) {
    is RequestResult.Success -> value
    is RequestResult.Failure -> fallback()
}

/** The value, or an exception carrying the [RequestError] message. */
public fun <T> RequestResult<T>.getOrThrow(): T = when (this) {
    is RequestResult.Success -> value
    is RequestResult.Failure -> throw KadreRequestException(error)
}

/** Thrown only by [getOrThrow]; every other path reports failures as [RequestResult]. */
public class KadreRequestException(public val error: RequestError) :
    IllegalStateException(error.message)
