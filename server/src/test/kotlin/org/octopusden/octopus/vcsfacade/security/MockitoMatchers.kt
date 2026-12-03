package org.octopusden.octopus.vcsfacade.security

import org.mockito.ArgumentMatchers

/**
 * [ArgumentMatchers.any] for a Kotlin parameter that is not nullable: it registers the matcher and hands back a
 * null that the mocked method never sees, as the mock answers before the method body runs.
 */
@Suppress("UNCHECKED_CAST")
fun <T> anyValue(): T {
    ArgumentMatchers.any<T>()
    return null as T
}
