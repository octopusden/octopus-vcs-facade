package org.octopusden.octopus.vcsfacade.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.octopusden.octopus.infrastructure.bitbucket.client.BitbucketClient
import org.octopusden.octopus.infrastructure.bitbucket.client.dto.BitbucketCreateRepository
import org.octopusden.octopus.infrastructure.bitbucket.client.dto.BitbucketLink
import org.octopusden.octopus.infrastructure.bitbucket.client.dto.BitbucketLinkName
import org.octopusden.octopus.infrastructure.bitbucket.client.dto.BitbucketLinks
import org.octopusden.octopus.infrastructure.bitbucket.client.dto.BitbucketRepository
import org.octopusden.octopus.infrastructure.gitea.client.GiteaClient
import org.octopusden.octopus.infrastructure.gitea.client.dto.GiteaCreateRepository
import org.octopusden.octopus.infrastructure.gitea.client.dto.GiteaRepository
import org.octopusden.octopus.vcsfacade.config.VcsProperties.Service.Provisioning
import org.octopusden.octopus.vcsfacade.dto.VcsServiceType
import org.octopusden.octopus.vcsfacade.service.impl.BitbucketService
import org.octopusden.octopus.vcsfacade.service.impl.GiteaService

/**
 * The provider calls a create uses: the create itself and the push target, through the provisioning client only.
 */
class ProvisioningCreateCallsTest {
    private val bitbucketClient = mock(BitbucketClient::class.java)
    private val giteaClient = mock(GiteaClient::class.java)

    // a service without a credential has no provisioning client, as in production
    private fun bitbucket(provisioning: Provisioning?) =
        BitbucketService(
            serviceProperties(VcsServiceType.BITBUCKET, provisioning),
            bitbucketClient.takeIf { provisioning?.hasCredential == true },
        )

    private fun gitea(provisioning: Provisioning?) =
        GiteaService(
            serviceProperties(VcsServiceType.GITEA, provisioning),
            giteaClient.takeIf { provisioning?.hasCredential == true },
        )

    private fun bitbucketRepository(vararg links: BitbucketLink): BitbucketRepository {
        val repository = mock(BitbucketRepository::class.java)
        `when`(repository.links).thenReturn(BitbucketLinks(links.toList()))
        return repository
    }

    private fun giteaRepository(cloneUrl: String?): GiteaRepository {
        val repository = mock(GiteaRepository::class.java)
        `when`(repository.cloneUrl).thenReturn(cloneUrl)
        return repository
    }

    private fun stubBitbucket(vararg links: BitbucketLink) {
        val repository = bitbucketRepository(*links)
        `when`(bitbucketClient.getRepository(GROUP, REPO)).thenReturn(repository)
    }

    private fun stubGitea(cloneUrl: String?) {
        val repository = giteaRepository(cloneUrl)
        `when`(giteaClient.getRepository(GROUP, REPO)).thenReturn(repository)
    }

    private fun arrangeClones() {
        stubBitbucket(HTTP_LINK)
        stubGitea(HTTP_URL)
    }

    // the DTOs have no equals, so the argument is read back from the recorded call
    private inline fun <reified T> sentTo(client: Any): T {
        val call = mockingDetails(client).invocations.single { it.method.name == "createRepository" }
        assertEquals(GROUP, call.getArgument<String>(0))
        return call.getArgument(1)
    }

    @Test
    fun `bitbucket create sends the name, description and default branch through the provisioning client`() {
        bitbucket(Provisioning(token = "t")).createRepository(GROUP, REPO, "A description", "develop")
        val dto = sentTo<BitbucketCreateRepository>(bitbucketClient)
        assertEquals(REPO, dto.name)
        assertEquals("A description", dto.description)
        assertEquals("develop", dto.defaultBranch)
    }

    @Test
    fun `gitea create sends the name, description and default branch through the provisioning client`() {
        gitea(Provisioning(token = "t")).createRepository(GROUP, REPO, "A description", "develop")
        val dto = sentTo<GiteaCreateRepository>(giteaClient)
        assertEquals(REPO, dto.name)
        assertEquals("A description", dto.description)
        assertEquals("develop", dto.defaultBranch)
    }

    @Test
    fun `bitbucket picks the HTTP clone link and ignores ssh`() {
        val service = bitbucket(Provisioning(token = "t"))
        stubBitbucket(BitbucketLink("ssh://git@host/p/r.git", BitbucketLinkName.SSH), HTTP_LINK)
        assertEquals(HTTP_URL, service.pushTarget(GROUP, REPO).cloneUrl)
    }

    @Test
    fun `a repository without an HTTP clone link has no push target`() {
        stubBitbucket(BitbucketLink("ssh://git@host/p/r.git", BitbucketLinkName.SSH))
        assertThrows(IllegalStateException::class.java) { bitbucket(Provisioning(token = "t")).pushTarget(GROUP, REPO) }
        stubGitea(null)
        assertThrows(IllegalStateException::class.java) { gitea(Provisioning(token = "t")).pushTarget(GROUP, REPO) }
    }

    @Test
    fun `a token is a bearer on bitbucket and the basic password on gitea`() {
        arrangeClones()
        val provisioning = Provisioning(token = "secret")
        assertEquals(PushTarget(HTTP_URL, PushAuth.Bearer("secret")), bitbucket(provisioning).pushTarget(GROUP, REPO))
        assertEquals(
            PushTarget(HTTP_URL, PushAuth.Basic("x-access-token", "secret")),
            gitea(provisioning).pushTarget(GROUP, REPO),
        )
    }

    @Test
    fun `a username and password are basic auth on both providers`() {
        arrangeClones()
        val provisioning = Provisioning(username = "u", password = "p")
        assertEquals(PushTarget(HTTP_URL, PushAuth.Basic("u", "p")), bitbucket(provisioning).pushTarget(GROUP, REPO))
        assertEquals(PushTarget(HTTP_URL, PushAuth.Basic("u", "p")), gitea(provisioning).pushTarget(GROUP, REPO))
    }

    @Test
    fun `without a provisioning credential nothing is created and there is no push target`() {
        listOf(Provisioning(allowedGroups = setOf(GROUP)), null).forEach { provisioning ->
            listOf(bitbucket(provisioning), gitea(provisioning)).forEach {
                assertThrows(IllegalStateException::class.java) { it.createRepository(GROUP, REPO, "d", "main") }
                assertThrows(IllegalStateException::class.java) { it.pushTarget(GROUP, REPO) }
            }
        }
        verifyNoInteractions(bitbucketClient, giteaClient)
    }

    @Test
    fun `push auth never prints the password or the token`() {
        val basic = PushAuth.Basic("user", "s3cret-password").toString()
        val bearer = PushAuth.Bearer("s3cret-token").toString()
        assertFalse(basic.contains("s3cret"))
        assertFalse(bearer.contains("s3cret"))
        assertFalse(PushTarget(HTTP_URL, PushAuth.Basic("user", "s3cret-password")).toString().contains("s3cret"))
        assertEquals("Bearer", bearer)
    }

    companion object {
        private const val GROUP = "g"
        private const val REPO = "r"
        private const val HTTP_URL = "https://host/scm/g/r.git"
        private val HTTP_LINK = BitbucketLink(HTTP_URL, BitbucketLinkName.HTTP)
    }
}
