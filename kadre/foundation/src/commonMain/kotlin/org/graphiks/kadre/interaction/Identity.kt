package org.graphiks.kadre.interaction

import org.graphiks.kadre.diagnostics.ExperimentalKadreApi

@ExperimentalKadreApi
public class InteractionToken internal constructor(private val value: Long) {
    init { require(value >= 0) }
    override fun equals(other: Any?): Boolean = other is InteractionToken && value == other.value
    override fun hashCode(): Int = value.hashCode()
    override fun toString(): String = "InteractionToken(<redacted>)"
}

@ExperimentalKadreApi
public class InteractionRequestId internal constructor(private val value: Long) {
    init { require(value >= 0) }
    override fun equals(other: Any?): Boolean = other is InteractionRequestId && value == other.value
    override fun hashCode(): Int = value.hashCode()
    override fun toString(): String = "InteractionRequestId(<redacted>)"
}
