package org.octopusden.octopus.vcsfacade.security

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyMap
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.octopusden.cloud.commons.security.client.AuthServerClient
import org.octopusden.octopus.infrastructure.gitea.client.GiteaClient
import org.octopusden.octopus.infrastructure.gitea.client.dto.GiteaOrganization
import org.octopusden.octopus.infrastructure.gitea.client.dto.GiteaRepository
import org.octopusden.octopus.vcsfacade.client.common.dto.CreateRepositoryResult
import org.octopusden.octopus.vcsfacade.client.common.dto.Repository
import org.octopusden.octopus.vcsfacade.client.common.dto.RepositoryState
import org.octopusden.octopus.vcsfacade.client.common.dto.RepositoryStatus
import org.octopusden.octopus.vcsfacade.client.common.exception.RepositoryConflictException
import org.octopusden.octopus.vcsfacade.client.common.exception.RepositoryEmptyException
import org.octopusden.octopus.vcsfacade.client.common.exception.RepositoryExistsException
import org.octopusden.octopus.vcsfacade.config.VcsProperties.Service.Provisioning
import org.octopusden.octopus.vcsfacade.dto.VcsServiceType
import org.octopusden.octopus.vcsfacade.service.CreateRequest
import org.octopusden.octopus.vcsfacade.service.ProvisioningProvider
import org.octopusden.octopus.vcsfacade.service.RepositoryCreator
import org.octopusden.octopus.vcsfacade.service.TestZips
import org.octopusden.octopus.vcsfacade.service.impl.GiteaService
import org.octopusden.octopus.vcsfacade.service.serviceProperties
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest
import org.springframework.boot.test.mock.mockito.MockBean
import org.springframework.http.MediaType
import org.springframework.mock.web.MockMultipartFile
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.ContextConfiguration
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.request.RequestPostProcessor
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.octopusden.octopus.infrastructure.gitea.client.exception.NotFoundException as GiteaNotFoundException

/**
 * Provisioning on, the auth server replaced by a mock: the roles come from the token's authorities,
 * the permission from `octopus-security.roles`.
 */
@WebMvcTest(
    properties = [
        "vcs-facade.provisioning.enabled=true",
        "vcs-facade.provisioning.commit-author.name=Provisioner",
        "vcs-facade.provisioning.commit-author.email=provisioner@example.org",
        "auth-server.url=http://localhost:0",
        "auth-server.realm=test",
        "octopus-security.roles.ROLE_PROVISIONER=CREATE_REPOSITORIES",
    ],
)
@ContextConfiguration(classes = [ExistingEndpointsTest.WebTestConfig::class])
@MockBean(AuthServerClient::class)
class ProvisioningEnabledTest : ExistingEndpointsTest() {
    @Autowired
    private lateinit var mockMvc: MockMvc

    @MockBean
    private lateinit var creator: RepositoryCreator

    private val noCredentialClient = mock(GiteaClient::class.java)

    private val provisioningPaths = listOf("/rest/api/2/groups", "/rest/api/2/repository/state")

    private val provisioner = jwt().authorities(SimpleGrantedAuthority("ROLE_PROVISIONER"))
    private val stranger = jwt().authorities(SimpleGrantedAuthority("ROLE_SOMETHING_ELSE"))
    private val presentState = RepositoryState(RepositoryStatus.PRESENT, "m-1", "main", hasCommits = true, rootCommitMarker = "m-1")

    private fun call(
        path: String,
        auth: RequestPostProcessor? = null,
        sshUrl: String = SSH_URL,
    ): ResultActions =
        mockMvc.perform(
            get(path)
                .param("sshUrl", sshUrl)
                .accept(MediaType.APPLICATION_JSON)
                .also { builder -> auth?.let { builder.with(it) } },
        )

    // No CSRF token anywhere below: the create is exempted from it.
    private fun create(
        auth: RequestPostProcessor? = null,
        sshUrl: String = SSH_URL,
        marker: String? = "m-1",
        branch: String? = "main",
    ): ResultActions =
        mockMvc.perform(
            multipart("/rest/api/2/repository")
                .file(MockMultipartFile("content", "content.zip", "application/zip", TestZips.zip { file("a.txt") }))
                .queryParam("sshUrl", sshUrl)
                .also { builder ->
                    marker?.let { builder.param("marker", it) }
                    branch?.let { builder.param("branch", it) }
                }.accept(MediaType.APPLICATION_JSON)
                .also { builder -> auth?.let { builder.with(it) } },
        )

    @Test
    fun `create without a token answers 401 with a JSON body`() {
        create()
            .andExpect(status().isUnauthorized)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(jsonPath("$.errorCode").value("UNAUTHORIZED"))
            .andExpect(jsonPath("$.errorMessage").isNotEmpty)
    }

    @Test
    fun `create with a token without the permission answers 403 with a JSON body`() {
        create(stranger)
            .andExpect(status().isForbidden)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(jsonPath("$.errorCode").value("FORBIDDEN"))
            .andExpect(jsonPath("$.errorMessage").isNotEmpty)
    }

    @Test
    fun `create on a service without a provisioning credential answers 403 TARGET_NOT_ALLOWED and calls no VCS`() {
        val client = serveWithCredential()
        create(provisioner, NO_CREDENTIAL_URL)
            .andExpect(status().isForbidden)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(jsonPath("$.errorCode").value("TARGET_NOT_ALLOWED"))
        verifyNoInteractions(client)
        verifyNoInteractions(noCredentialClient)
        verifyNoInteractions(creator)
    }

    private fun stubCreator(result: CreateRepositoryResult) {
        `when`(creator.create(anyValue(), anyString(), anyString(), anyValue())).thenReturn(result)
    }

    private fun createWithoutContent() =
        mockMvc.perform(
            multipart("/rest/api/2/repository")
                .queryParam("sshUrl", CREDENTIAL_URL)
                .param("marker", "m-1")
                .param("branch", "main")
                .accept(MediaType.APPLICATION_JSON)
                .with(provisioner),
        )

    @Test
    fun `create answers 201 with the result when the repository was created`() {
        serveWithCredential()
        stubCreator(CreateRepositoryResult(true, presentState))
        createWithZip(TestZips.zip { file("a.txt") })
            .andExpect(status().isCreated)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(jsonPath("$.created").value(true))
            .andExpect(jsonPath("$.state.status").value("PRESENT"))
            .andExpect(jsonPath("$.state.marker").value("m-1"))
            .andExpect(jsonPath("$.state.defaultBranch").value("main"))
            .andExpect(jsonPath("$.state.hasCommits").value(true))
    }

    @Test
    fun `create answers 200 with the result when the repository was already provisioned`() {
        serveWithCredential()
        stubCreator(CreateRepositoryResult(false, presentState))
        createWithZip(TestZips.zip { file("a.txt") })
            .andExpect(status().isOk)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(jsonPath("$.created").value(false))
            .andExpect(jsonPath("$.state.marker").value("m-1"))
    }

    @Test
    fun `create answers 409 REPOSITORY_EXISTS with the repository state`() {
        serveWithCredential()
        val state = RepositoryState(RepositoryStatus.PRESENT, "other", "main")
        `when`(creator.create(anyValue(), anyString(), anyString(), anyValue())).thenThrow(RepositoryExistsException("exists", state))
        createWithZip(TestZips.zip { file("a.txt") })
            .andExpect(status().isConflict)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(jsonPath("$.errorCode").value("REPOSITORY_EXISTS"))
            .andExpect(jsonPath("$.errorMessage").value("exists"))
            .andExpect(jsonPath("$.repositoryState.status").value("PRESENT"))
            .andExpect(jsonPath("$.repositoryState.marker").value("other"))
            .andExpect(jsonPath("$.repositoryState.defaultBranch").value("main"))
    }

    @Test
    fun `create answers 409 REPOSITORY_CONFLICT with the repository state`() {
        serveWithCredential()
        val state = RepositoryState(RepositoryStatus.PRESENT, "m-1", "develop", hasCommits = true)
        `when`(creator.create(anyValue(), anyString(), anyString(), anyValue())).thenThrow(RepositoryConflictException("conflict", state))
        createWithZip(TestZips.zip { file("a.txt") })
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.errorCode").value("REPOSITORY_CONFLICT"))
            .andExpect(jsonPath("$.repositoryState.marker").value("m-1"))
            .andExpect(jsonPath("$.repositoryState.defaultBranch").value("develop"))
            .andExpect(jsonPath("$.repositoryState.hasCommits").value(true))
    }

    @Test
    fun `create answers 502 REPOSITORY_EMPTY when the content could not be pushed`() {
        serveWithCredential()
        `when`(creator.create(anyValue(), anyString(), anyString(), anyValue())).thenThrow(RepositoryEmptyException("push failed"))
        createWithZip(TestZips.zip { file("a.txt") })
            .andExpect(status().isBadGateway)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(jsonPath("$.errorCode").value("REPOSITORY_EMPTY"))
            .andExpect(jsonPath("$.repositoryState").doesNotExist())
    }

    @Test
    fun `create hands the target, the checked request and the zip to the creator`() {
        val client = serveWithCredential()
        var provider: ProvisioningProvider? = null
        var target: Pair<String, String>? = null
        var request: CreateRequest? = null
        `when`(creator.create(anyValue(), anyString(), anyString(), anyValue())).thenAnswer {
            provider = it.getArgument(0)
            target = it.getArgument<String>(1) to it.getArgument<String>(2)
            request = it.getArgument(3)
            CreateRepositoryResult(true, presentState)
        }
        val zip = TestZips.zip { executable("run.sh").file("src/a.txt") }
        mockMvc
            .perform(
                multipart("/rest/api/2/repository")
                    .file(MockMultipartFile("content", "content.zip", "application/zip", zip))
                    .queryParam("sshUrl", CREDENTIAL_URL)
                    .param("marker", "m-1")
                    .param("branch", "develop")
                    .param("commitMessage", "first")
                    .accept(MediaType.APPLICATION_JSON)
                    .with(provisioner),
            ).andExpect(status().isCreated)
        assertEquals("team-a" to "repo", target)
        val captured = request
        assertNotNull(captured)
        assertEquals("m-1", captured!!.marker)
        assertEquals("develop", captured.branch)
        assertEquals("first", captured.commitMessage)
        assertEquals(
            setOf("run.sh", "src/a.txt"),
            captured.content!!
                .entries
                .map { it.path }
                .toSet(),
        )
        // The provider wraps the service of the target: its read goes to that service's client.
        `when`(client.getRepository("team-a", "repo")).thenThrow(GiteaNotFoundException("no such repository"))
        provider!!.getRepositoryState("team-a", "repo")
        verify(client).getRepository("team-a", "repo")
    }

    @Test
    fun `create without any content part hands no content to the creator`() {
        serveWithCredential()
        var request: CreateRequest? = null
        `when`(creator.create(anyValue(), anyString(), anyString(), anyValue())).thenAnswer {
            request = it.getArgument(3)
            CreateRepositoryResult(true, presentState)
        }
        createWithoutContent().andExpect(status().isCreated)
        assertEquals("m-1", request!!.marker)
        assertEquals("main", request!!.branch)
        assertNull(request!!.commitMessage)
        assertNull(request!!.content)
    }

    @Test
    fun `create with an invalid marker or a missing branch answers 400 INVALID_REQUEST and calls no VCS`() {
        val client = serveWithCredential()
        listOf("m 1\nx" to "main", " m-1" to "main", "m".repeat(256) to "main", "m-1" to null, "m-1" to " ", null to "main").forEach {
            create(provisioner, CREDENTIAL_URL, it.first, it.second)
                .andExpect(status().isBadRequest)
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.errorCode").value("INVALID_REQUEST"))
        }
        verifyNoInteractions(client)
        verifyNoInteractions(creator)
    }

    @Test
    fun `create with a JSON body answers 415 OTHER and calls no VCS`() {
        val client = serveWithCredential()
        mockMvc
            .perform(
                post("/rest/api/2/repository")
                    .queryParam("sshUrl", CREDENTIAL_URL)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"marker":"m-1","branch":"main"}""")
                    .accept(MediaType.APPLICATION_JSON)
                    .with(provisioner),
            ).andExpect(status().isUnsupportedMediaType)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(jsonPath("$.errorCode").value("OTHER"))
            .andExpect(jsonPath("$.errorMessage").isNotEmpty)
        verifyNoInteractions(client)
    }

    @Test
    fun `create without a Content-Type answers 415 OTHER and calls no VCS`() {
        val client = serveWithCredential()
        mockMvc
            .perform(
                post("/rest/api/2/repository")
                    .queryParam("sshUrl", CREDENTIAL_URL)
                    .accept(MediaType.APPLICATION_JSON)
                    .with(provisioner),
            ).andExpect(status().isUnsupportedMediaType)
            .andExpect(jsonPath("$.errorCode").value("OTHER"))
        verifyNoInteractions(client)
    }

    @Test
    fun `the permission is checked before the media type`() {
        // The chain answers before any handler is chosen, so a caller who may not create never learns about the media type.
        mockMvc
            .perform(post("/rest/api/2/repository").queryParam("sshUrl", CREDENTIAL_URL).contentType(MediaType.APPLICATION_JSON))
            .andExpect(status().isUnauthorized)
        mockMvc
            .perform(
                post("/rest/api/2/repository")
                    .queryParam("sshUrl", CREDENTIAL_URL)
                    .contentType(MediaType.APPLICATION_JSON)
                    .with(stranger),
            ).andExpect(status().isForbidden)
    }

    @Test
    fun `create with an invalid branch name answers 400 INVALID_REQUEST and calls no VCS`() {
        val client = serveWithCredential()
        listOf("a..b", "a b", "a~b", "/a", "a.lock").forEach {
            create(provisioner, CREDENTIAL_URL, branch = it)
                .andExpect(status().isBadRequest)
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.errorCode").value("INVALID_REQUEST"))
        }
        verifyNoInteractions(client)
        verifyNoInteractions(creator)
    }

    private fun createWithZip(
        zip: ByteArray,
        sshUrl: String = CREDENTIAL_URL,
        marker: String = "m-1",
    ) = mockMvc.perform(
        multipart("/rest/api/2/repository")
            .file(MockMultipartFile("content", "content.zip", "application/zip", zip))
            .queryParam("sshUrl", sshUrl)
            .param("marker", marker)
            .param("branch", "main")
            .accept(MediaType.APPLICATION_JSON)
            .with(provisioner),
    )

    @Test
    fun `create with an invalid zip answers 400 INVALID_CONTENT naming the entry and calls no VCS`() {
        val client = serveWithCredential()
        createWithZip(TestZips.zip { file("ok.txt").file("a/.git/HEAD") })
            .andExpect(status().isBadRequest)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(jsonPath("$.errorCode").value("INVALID_CONTENT"))
            .andExpect(jsonPath("$.errorMessage").value(org.hamcrest.Matchers.containsString("a/.git/HEAD")))
        createWithZip("not a zip".toByteArray())
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.errorCode").value("INVALID_CONTENT"))
        verifyNoInteractions(client)
        verifyNoInteractions(creator)
    }

    @Test
    fun `create with a content part that is not a file answers 400 INVALID_CONTENT and calls no VCS`() {
        val client = serveWithCredential()
        mockMvc
            .perform(
                multipart("/rest/api/2/repository")
                    .queryParam("sshUrl", CREDENTIAL_URL)
                    .param("marker", "m-1")
                    .param("branch", "main")
                    .param("content", "not a file")
                    .accept(MediaType.APPLICATION_JSON)
                    .with(provisioner),
            ).andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.errorCode").value("INVALID_CONTENT"))
        verifyNoInteractions(client)
        verifyNoInteractions(creator)
    }

    @Test
    fun `the request is checked before the zip, the target before both`() {
        serveWithCredential()
        val badZip = TestZips.zip { file("../x") }
        createWithZip(badZip, marker = " bad")
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.errorCode").value("INVALID_REQUEST"))
        createWithZip(badZip, sshUrl = NO_CREDENTIAL_URL, marker = " bad")
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.errorCode").value("TARGET_NOT_ALLOWED"))
    }

    @Test
    fun `the target is checked before the request`() {
        serveWithCredential()
        create(provisioner, NO_CREDENTIAL_URL, marker = " bad", branch = null)
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.errorCode").value("TARGET_NOT_ALLOWED"))
    }

    @Test
    fun `no token answers 401 with a JSON body on both reads`() {
        provisioningPaths.forEach { path ->
            call(path)
                .andExpect(status().isUnauthorized)
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.errorCode").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.errorMessage").isNotEmpty)
        }
    }

    @Test
    fun `a HEAD without a token answers 401 on both reads`() {
        // Spring MVC serves HEAD from the GET handlers, so security has to cover it too.
        provisioningPaths.forEach { path ->
            mockMvc.perform(head(path).param("sshUrl", SSH_URL)).andExpect(status().isUnauthorized)
        }
    }

    @Test
    fun `a rejected token answers 401 with a JSON body`() {
        mockMvc
            .perform(
                get("/rest/api/2/groups")
                    .param("sshUrl", SSH_URL)
                    .header("Authorization", "Bearer not-a-jwt"),
            ).andExpect(status().isUnauthorized)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(jsonPath("$.errorCode").value("UNAUTHORIZED"))
            .andExpect(jsonPath("$.errorMessage").isNotEmpty)
    }

    @Test
    fun `a token without the permission answers 403 with a JSON body on both reads`() {
        provisioningPaths.forEach { path ->
            call(path, stranger)
                .andExpect(status().isForbidden)
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.errorCode").value("FORBIDDEN"))
                .andExpect(jsonPath("$.errorMessage").isNotEmpty)
        }
    }

    @Test
    fun `a wrong method on a provisioning path passes security and answers 405`() {
        provisioningPaths.forEach { path ->
            mockMvc.perform(post(path).param("sshUrl", SSH_URL)).andExpect(status().isMethodNotAllowed)
        }
        mockMvc.perform(put("/rest/api/2/repository").param("sshUrl", SSH_URL)).andExpect(status().isMethodNotAllowed)
    }

    @Test
    fun `an existing GET carries no Spring Security response headers`() {
        `when`(vcsManager.getRepository(anyString())).thenReturn(Repository(SSH_URL, "http://host/team-a/repo"))
        val response = mockMvc.perform(get("/rest/api/2/repository").param("sshUrl", SSH_URL)).andReturn().response
        listOf("Cache-Control", "Pragma", "Expires", "X-Content-Type-Options", "X-Frame-Options", "X-XSS-Protection")
            .forEach { assertFalse(response.containsHeader(it), "$it is set: ${response.getHeaders(it)}") }
    }

    @Test
    fun `the state read answers PRESENT with its fields`() {
        val client = serveWithCredential()
        `when`(client.getRepository("team-a", "repo")).thenReturn(
            GiteaRepository(
                id = 1,
                name = "repo",
                fullName = "team-a/repo",
                avatarUrl = "",
                description = "m-1",
                defaultBranch = "main",
                empty = true,
            ),
        )
        call("/rest/api/2/repository/state", provisioner, CREDENTIAL_URL)
            .andExpect(status().isOk)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(jsonPath("$.status").value("PRESENT"))
            .andExpect(jsonPath("$.marker").value("m-1"))
            .andExpect(jsonPath("$.defaultBranch").value("main"))
            .andExpect(jsonPath("$.hasCommits").value(false))
            .andExpect(jsonPath("$.rootCommitMarker").doesNotExist())
    }

    @Test
    fun `the state read answers MISSING when the provider does not find the repository`() {
        val client = serveWithCredential()
        `when`(client.getRepository("team-a", "repo")).thenThrow(GiteaNotFoundException("no such repository"))
        call("/rest/api/2/repository/state", provisioner, CREDENTIAL_URL)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("MISSING"))
            .andExpect(jsonPath("$.hasCommits").value(false))
    }

    @Test
    fun `the state read answers 500 OTHER and no status when the provider fails`() {
        val client = serveWithCredential()
        `when`(client.getRepository("team-a", "repo")).thenThrow(IllegalStateException("provider down"))
        call("/rest/api/2/repository/state", provisioner, CREDENTIAL_URL)
            .andExpect(status().isInternalServerError)
            .andExpect(jsonPath("$.errorCode").value("OTHER"))
            .andExpect(jsonPath("$.status").doesNotExist())
    }

    @Test
    fun `the state read answers 500 OTHER and not MISSING when the history disappears after the repository was found`() {
        val client = serveWithCredential()
        `when`(client.getRepository("team-a", "repo")).thenReturn(
            GiteaRepository(
                id = 1,
                name = "repo",
                fullName = "team-a/repo",
                avatarUrl = "",
                description = "m-1",
                defaultBranch = "main",
                empty = false,
            ),
        )
        `when`(client.getCommits(anyString(), anyString(), anyMap())).thenThrow(GiteaNotFoundException("gone"))
        call("/rest/api/2/repository/state", provisioner, CREDENTIAL_URL)
            .andExpect(status().isInternalServerError)
            .andExpect(jsonPath("$.errorCode").value("OTHER"))
            .andExpect(jsonPath("$.status").doesNotExist())
    }

    @Test
    fun `the group check answers exists true for a group the provider finds`() {
        serveWithCredential().also { `when`(it.getOrganization("team-a")).thenReturn(mock(GiteaOrganization::class.java)) }
        call("/rest/api/2/groups", provisioner, CREDENTIAL_URL)
            .andExpect(status().isOk)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(jsonPath("$.exists").value(true))
    }

    @Test
    fun `the group check answers exists false when the provider does not find the group`() {
        serveWithCredential().also { `when`(it.getOrganization("team-a")).thenThrow(GiteaNotFoundException("no such organisation")) }
        call("/rest/api/2/groups", provisioner, CREDENTIAL_URL)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.exists").value(false))
    }

    @Test
    fun `the group check answers 500 and never exists false when the provider fails`() {
        serveWithCredential().also { `when`(it.getOrganization("team-a")).thenThrow(IllegalStateException("provider down")) }
        call("/rest/api/2/groups", provisioner, CREDENTIAL_URL)
            .andExpect(status().isInternalServerError)
            .andExpect(jsonPath("$.errorCode").value("OTHER"))
            .andExpect(jsonPath("$.exists").doesNotExist())
    }

    @Test
    fun `a VCS without a provisioning credential answers 403 TARGET_NOT_ALLOWED on both reads and calls no VCS`() {
        val client = serveWithCredential()
        provisioningPaths.forEach { path ->
            call(path, provisioner, NO_CREDENTIAL_URL)
                .andExpect(status().isForbidden)
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.errorCode").value("TARGET_NOT_ALLOWED"))
        }
        verifyNoInteractions(client)
        verifyNoInteractions(noCredentialClient)
    }

    @Test
    fun `any group passes the target check on both reads when the service has a credential`() {
        val client = serveWithCredential()
        `when`(client.getOrganization("other")).thenReturn(mock(GiteaOrganization::class.java))
        call("/rest/api/2/groups", provisioner, OTHER_GROUP_URL)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.exists").value(true))
        `when`(client.getRepository("other", "repo")).thenThrow(GiteaNotFoundException("no such repository"))
        call("/rest/api/2/repository/state", provisioner, OTHER_GROUP_URL)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("MISSING"))
        verify(client).getOrganization("other")
        verify(client).getRepository("other", "repo")
    }

    @Test
    fun `a malformed group answers 400 INVALID_REQUEST on both reads and the create and calls no VCS`() {
        val client = serveWithCredential()
        listOf(
            "ssh://git@gitea.example.org/../user/repo.git",
            "ssh://git@gitea.example.org/%2e%2e/repo.git",
            "ssh://git@gitea.example.org/~jdoe/repo.git",
        ).forEach { sshUrl ->
            provisioningPaths.forEach { path ->
                call(path, provisioner, sshUrl)
                    .andExpect(status().isBadRequest)
                    .andExpect(jsonPath("$.errorCode").value("INVALID_REQUEST"))
            }
            create(provisioner, sshUrl)
                .andExpect(status().isBadRequest)
                .andExpect(jsonPath("$.errorCode").value("INVALID_REQUEST"))
        }
        verifyNoInteractions(client)
        verifyNoInteractions(noCredentialClient)
        verifyNoInteractions(creator)
    }

    @Test
    fun `an sshUrl no VCS supports answers 400 INVALID_REQUEST on both reads`() {
        `when`(vcsManager.getVcsServiceForSshUrl(anyString())).thenThrow(IllegalStateException("There is no configured VCS service"))
        provisioningPaths.forEach { path ->
            call(path, provisioner, "ssh://git@elsewhere/team-a/repo.git")
                .andExpect(status().isBadRequest)
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.errorCode").value("INVALID_REQUEST"))
        }
    }

    @Test
    fun `a missing sshUrl answers 400 INVALID_REQUEST on both reads`() {
        provisioningPaths.forEach { path ->
            mockMvc
                .perform(get(path).accept(MediaType.APPLICATION_JSON).with(provisioner))
                .andExpect(status().isBadRequest)
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.errorCode").value("INVALID_REQUEST"))
        }
    }

    @Test
    fun `the permission is checked before the target`() {
        serveWithCredential()
        call("/rest/api/2/groups", stranger, NO_CREDENTIAL_URL)
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.errorCode").value("FORBIDDEN"))
    }

    /**
     * Serves a Gitea service with a provisioning credential for any sshUrl, except [NO_CREDENTIAL_URL], which a second
     * service without one answers; the returned mock is the first service's client, [noCredentialClient] the second's.
     */
    private fun serveWithCredential(): GiteaClient {
        val client = mock(GiteaClient::class.java)
        val provisioning = Provisioning(token = "t")
        val service = GiteaService(serviceProperties(VcsServiceType.GITEA, provisioning), client)
        `when`(vcsManager.getVcsServiceForSshUrl(anyString())).thenReturn(service)
        val noCredentialService = GiteaService(
            serviceProperties(VcsServiceType.GITEA, null, sshUrl = NO_CREDENTIAL_SSH_URL),
            noCredentialClient,
        )
        `when`(vcsManager.getVcsServiceForSshUrl(NO_CREDENTIAL_URL)).thenReturn(noCredentialService)
        return client
    }

    companion object {
        private const val SSH_URL = "ssh://git@host/team-a/repo.git"
        private const val CREDENTIAL_URL = "ssh://git@gitea.example.org/team-a/repo.git"
        private const val OTHER_GROUP_URL = "ssh://git@gitea.example.org/other/repo.git"
        private const val NO_CREDENTIAL_SSH_URL = "ssh://git@nocredential.example.org"
        private const val NO_CREDENTIAL_URL = "$NO_CREDENTIAL_SSH_URL/team-a/repo.git"
    }
}
