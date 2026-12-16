package org.octopusden.octopus.vcsfacade.security

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.octopusden.cloud.commons.security.client.AuthServerClient
import org.springdoc.core.configuration.SpringDocConfiguration
import org.springdoc.core.properties.SpringDocConfigProperties
import org.springdoc.webmvc.core.configuration.SpringDocWebMvcConfiguration
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.mock.mockito.MockBean
import org.springframework.context.annotation.Import
import org.springframework.test.context.ContextConfiguration
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get

/**
 * The generated API description of the provisioning operations: the create has `sshUrl` as its only parameter and takes
 * its parts as a multipart body, and each operation lists exactly the statuses it declares.
 */
@WebMvcTest(
    properties = [
        "vcs-facade.provisioning.enabled=true",
        "auth-server.url=http://localhost:0",
        "auth-server.realm=test",
        "octopus-security.roles.ROLE_PROVISIONER=CREATE_REPOSITORIES",
        "vcs-facade.provisioning.commit-author.name=Provisioner",
        "vcs-facade.provisioning.commit-author.email=provisioner@example.org",
    ],
)
@ContextConfiguration(classes = [ExistingEndpointsTest.WebTestConfig::class, ProvisioningOpenApiTest.OpenApiConfig::class])
@MockBean(AuthServerClient::class)
class ProvisioningOpenApiTest : ExistingEndpointsTest() {
    @TestConfiguration
    @Import(SpringDocConfiguration::class, SpringDocWebMvcConfiguration::class, SpringDocConfigProperties::class)
    class OpenApiConfig

    @Autowired
    private lateinit var mockMvc: MockMvc

    private fun createOperation(): JsonNode {
        val body = mockMvc
            .perform(get("/v3/api-docs"))
            .andReturn()
            .response.contentAsString
        return ObjectMapper().readTree(body).at("/paths/~1rest~1api~12~1repository/post")
    }

    @Test
    fun `the create lists only sshUrl as a parameter`() {
        val parameters = createOperation().path("parameters")
        assertEquals(listOf("sshUrl"), parameters.map { it.path("name").asText() })
        assertEquals("query", parameters[0].path("in").asText())
        assertTrue(parameters[0].path("required").asBoolean())
    }

    @Test
    fun `the create takes its parts as a multipart body`() {
        val multipart = createOperation().at("/requestBody/content/multipart~1form-data")
        assertTrue(createOperation().at("/requestBody/required").asBoolean())
        val schema = multipart.path("schema")
        val properties = schema.path("properties")
        assertEquals(setOf("marker", "branch", "commitMessage", "content"), properties.fieldNames().asSequence().toSet())
        assertEquals(setOf("marker", "branch"), schema.path("required").map { it.asText() }.toSet())
        assertEquals("binary", properties.path("content").path("format").asText())
        listOf("marker", "branch", "commitMessage", "content").forEach {
            assertTrue(
                properties
                    .path(it)
                    .path("description")
                    .asText()
                    .isNotBlank(),
                "no description for $it",
            )
        }
    }

    private fun statuses(
        path: String,
        method: String,
    ): Set<String> {
        val body = mockMvc
            .perform(get("/v3/api-docs"))
            .andReturn()
            .response.contentAsString
        return ObjectMapper()
            .readTree(body)
            .path("paths")
            .path(path)
            .path(method)
            .path("responses")
            .fieldNames()
            .asSequence()
            .toSet()
    }

    @Test
    fun `the group check lists exactly its declared statuses`() {
        assertEquals(setOf("200", "400", "401", "403", "500"), statuses("/rest/api/2/groups", "get"))
    }

    @Test
    fun `the state read lists exactly its declared statuses`() {
        assertEquals(setOf("200", "400", "401", "403", "500"), statuses("/rest/api/2/repository/state", "get"))
    }

    @Test
    fun `the create lists exactly its declared statuses`() {
        assertEquals(
            setOf("200", "201", "400", "401", "403", "409", "413", "415", "500", "502"),
            statuses("/rest/api/2/repository", "post"),
        )
    }

    @Test
    fun `the operations of other controllers keep their statuses`() {
        assertTrue("202" in statuses("/rest/api/2/repository", "get"))
    }
}
