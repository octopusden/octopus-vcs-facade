package org.octopusden.octopus.vcsfacade.client.common.dto

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ErrorResponseTest {
    private val mapper = jacksonObjectMapper()
    private val state = RepositoryState(RepositoryStatus.PRESENT, "m1", "main", hasCommits = true, rootCommitMarker = "m1")

    @Test
    fun `an error without a state has no repositoryState key`() {
        val json = mapper.writeValueAsString(ErrorResponse(VcsFacadeErrorCode.OTHER, "msg"))
        val tree = mapper.readTree(json)
        assertFalse(tree.has("repositoryState"), json)
        assertEquals(2, tree.size(), json)
    }

    @Test
    fun `an error with a state carries it`() {
        val json = mapper.writeValueAsString(ErrorResponse(VcsFacadeErrorCode.OTHER, "msg", state))
        assertTrue(mapper.readTree(json).has("repositoryState"), json)
    }

    @Test
    fun `both forms round trip`() {
        listOf(ErrorResponse(VcsFacadeErrorCode.OTHER, "msg"), ErrorResponse(VcsFacadeErrorCode.OTHER, "msg", state)).forEach {
            assertEquals(it, mapper.readValue<ErrorResponse>(mapper.writeValueAsString(it)))
        }
    }

    @Test
    fun `a body from before the state was added is read with no state, and unknown fields are skipped`() {
        val strict: ObjectMapper = jacksonObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)
        val read = strict.readValue<ErrorResponse>("""{"errorCode":"OTHER","errorMessage":"msg","added":1}""")
        assertNull(read.repositoryState)
    }

    @Test
    fun `the two parameter forms of the earlier version keep working`() {
        val response = ErrorResponse(VcsFacadeErrorCode.OTHER, "msg", state)
        assertEquals(state, response.copy(errorMessage = "other").repositoryState)
        assertEquals("other", response.copy(errorMessage = "other").errorMessage)
        assertNull(response.copy(repositoryState = null).repositoryState)
    }
}
