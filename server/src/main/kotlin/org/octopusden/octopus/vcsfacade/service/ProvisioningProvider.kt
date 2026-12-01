package org.octopusden.octopus.vcsfacade.service

import org.octopusden.octopus.vcsfacade.client.common.dto.RepositoryState

/**
 * What a create needs from a VCS; a fake stands in for it in the decision tests.
 */
interface ProvisioningProvider {
    fun getRepositoryState(
        group: String,
        repository: String,
    ): RepositoryState

    /**
     * Creates the repository with its description and default branch in the one provider call; visibility stays at
     * the provider's default.
     */
    fun createRepository(
        group: String,
        repository: String,
        description: String,
        defaultBranch: String,
    )

    /**
     * Whether the Bitbucket project or Gitea organisation exists; any failure of the check propagates.
     */
    fun groupExists(group: String): Boolean

    fun pushTarget(
        group: String,
        repository: String,
    ): PushTarget
}

/**
 * A [VcsService] as the [ProvisioningProvider] a create works with.
 */
class VcsServiceProvisioningProvider(
    private val service: VcsService,
) : ProvisioningProvider {
    override fun getRepositoryState(
        group: String,
        repository: String,
    ) = service.getRepositoryState(group, repository)

    override fun createRepository(
        group: String,
        repository: String,
        description: String,
        defaultBranch: String,
    ) = service.createRepository(group, repository, description, defaultBranch)

    override fun groupExists(group: String) = service.groupExists(group)

    override fun pushTarget(
        group: String,
        repository: String,
    ) = service.pushTarget(group, repository)
}
