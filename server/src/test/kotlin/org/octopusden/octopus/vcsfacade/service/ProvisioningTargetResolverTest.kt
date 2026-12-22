package org.octopusden.octopus.vcsfacade.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.octopusden.octopus.vcsfacade.client.common.exception.InvalidRequestException
import org.octopusden.octopus.vcsfacade.client.common.exception.TargetNotAllowedException
import org.octopusden.octopus.vcsfacade.config.VcsProperties
import org.octopusden.octopus.vcsfacade.config.VcsProperties.Service.Provisioning
import org.octopusden.octopus.vcsfacade.dto.VcsServiceType
import org.octopusden.octopus.vcsfacade.service.impl.VcsManagerImpl

class ProvisioningTargetResolverTest {
    private val vcsManager = mock(VcsManager::class.java)
    private val resolver = ProvisioningTargetResolver(vcsManager)

    private fun serve(
        type: VcsServiceType,
        provisioning: Provisioning?,
    ) = createService(type, provisioning).also { `when`(vcsManager.getVcsServiceForSshUrl(anyString())).thenReturn(it) }

    @Test
    fun `a group resolves to the service, group and repository`() {
        val service = serve(VcsServiceType.GITEA, Provisioning(token = "t"))
        val target = resolver.resolve("ssh://git@gitea.example.org/team-a/repo.git")
        assertSame(service, target.service)
        assertEquals("team-a", target.group)
        assertEquals("repo", target.repository)
    }

    @Test
    fun `group is lowercased`() {
        serve(VcsServiceType.BITBUCKET, Provisioning(token = "t"))
        assertEquals("proj", resolver.resolve("ssh://git@bitbucket.example.org/proj/repo.git").group)
        assertEquals("proj", resolver.resolve("ssh://git@bitbucket.example.org/scm/PROJ/repo.git").group)
    }

    @Test
    fun `any group resolves when the service has a credential`() {
        serve(VcsServiceType.GITEA, Provisioning(token = "t"))
        assertEquals("team-a", resolver.resolve("ssh://git@gitea.example.org/team-a/repo.git").group)
        assertEquals("team-b", resolver.resolve("ssh://git@gitea.example.org/team-b/repo.git").group)
    }

    @Test
    fun `a username and password resolve like a token`() {
        serve(VcsServiceType.GITEA, Provisioning(username = "u", password = "p"))
        assertEquals("team-b", resolver.resolve("ssh://git@gitea.example.org/team-b/repo.git").group)
    }

    @Test
    fun `plain group names resolve`() {
        serve(VcsServiceType.GITEA, Provisioning(token = "t"))
        listOf("team-a", "team_a", "team.a", "2024", "a", "0-x").forEach {
            assertEquals(it, resolver.resolve("ssh://git@gitea.example.org/$it/repo.git").group)
        }
        serve(VcsServiceType.BITBUCKET, Provisioning(token = "t"))
        assertEquals("proj1", resolver.resolve("ssh://git@bitbucket.example.org/PROJ1/repo.git").group)
        assertEquals("my_proj", resolver.resolve("ssh://git@bitbucket.example.org/scm/MY_PROJ/repo.git").group)
    }

    @Test
    fun `a group that is not a plain name is an invalid request`() {
        serve(VcsServiceType.GITEA, Provisioning(token = "t"))
        listOf("a/b", "..", ".", "../user", "%2e%2e", "%2e%2e%2fuser", "-x", ".hidden").forEach {
            assertThrows(InvalidRequestException::class.java, { resolver.resolve("ssh://git@gitea.example.org/$it/repo.git") }, it)
        }
    }

    @Test
    fun `a Bitbucket personal project is an invalid request, also in the scm form`() {
        serve(VcsServiceType.BITBUCKET, Provisioning(token = "t"))
        assertThrows(InvalidRequestException::class.java) { resolver.resolve("ssh://git@bitbucket.example.org/~jdoe/repo.git") }
        assertThrows(InvalidRequestException::class.java) { resolver.resolve("ssh://git@bitbucket.example.org/scm/~jdoe/repo.git") }
    }

    @Test
    fun `the group is checked before the credential`() {
        serve(VcsServiceType.GITEA, null)
        assertThrows(InvalidRequestException::class.java) { resolver.resolve("ssh://git@gitea.example.org/../user/repo.git") }
        assertThrows(TargetNotAllowedException::class.java) { resolver.resolve("ssh://git@gitea.example.org/team-a/repo.git") }
    }

    @Test
    fun `a service without a provisioning block is refused`() {
        serve(VcsServiceType.GITEA, null)
        assertThrows(TargetNotAllowedException::class.java) { resolver.resolve("ssh://git@gitea.example.org/team-a/repo.git") }
    }

    @Test
    fun `a provisioning block without a credential is refused`() {
        serve(VcsServiceType.GITEA, Provisioning())
        assertThrows(TargetNotAllowedException::class.java) { resolver.resolve("ssh://git@gitea.example.org/team-a/repo.git") }
    }

    @Test
    fun `a username without a password is no credential`() {
        serve(VcsServiceType.GITEA, Provisioning(username = "u"))
        assertThrows(TargetNotAllowedException::class.java) { resolver.resolve("ssh://git@gitea.example.org/team-a/repo.git") }
    }

    @Test
    fun `an url no service supports is an invalid request`() {
        `when`(vcsManager.getVcsServiceForSshUrl(anyString())).thenThrow(IllegalStateException("There is no configured VCS service"))
        assertThrows(InvalidRequestException::class.java) { resolver.resolve("ssh://git@elsewhere/team-a/repo.git") }
    }

    @Test
    fun `an url without a group and repository is an invalid request`() {
        val manager = VcsManagerImpl(
            VcsProperties(listOf(serviceProperties(VcsServiceType.GITEA, Provisioning(token = "t")))),
            null,
        )
        val resolver = ProvisioningTargetResolver(manager)
        listOf(
            "ssh://git@gitea.example.org/repo.git",
            "ssh://git@gitea.example.org/team-a/repo",
            "not an url",
        ).forEach { assertThrows(InvalidRequestException::class.java) { resolver.resolve(it) } }
    }
}
