package org.octopusden.octopus.vcsfacade.service

import org.octopusden.octopus.vcsfacade.client.common.exception.InvalidRequestException
import org.octopusden.octopus.vcsfacade.client.common.exception.TargetNotAllowedException
import org.octopusden.octopus.vcsfacade.security.ConditionalOnProvisioningEnabled
import org.springframework.stereotype.Service

/**
 * The VCS service, group and repository a provisioning call is about.
 */
data class ProvisioningTarget(
    val service: VcsService,
    val group: String,
    val repository: String,
)

/**
 * Settles what a provisioning call may touch, before any VCS is called.
 */
@Service
@ConditionalOnProvisioningEnabled
class ProvisioningTargetResolver(
    private val vcsManager: VcsManager,
) {
    /**
     * @throws InvalidRequestException when no configured VCS service supports [sshUrl], which then cannot be parsed either,
     * or when its group is not a plain project key or organisation name
     * @throws TargetNotAllowedException when the service has no provisioning credential
     */
    fun resolve(sshUrl: String): ProvisioningTarget {
        // `getVcsServiceForSshUrl` signals an unsupported url with `IllegalStateException`; only that call is translated.
        val service = try {
            vcsManager.getVcsServiceForSshUrl(sshUrl)
        } catch (e: IllegalStateException) {
            throw InvalidRequestException("No configured VCS service supports '$sshUrl'").apply { initCause(e) }
        }
        val (group, repository) = service.parse(sshUrl)
        requirePlainGroup(group, sshUrl)
        if (!service.hasProvisioningCredential()) {
            throw TargetNotAllowedException("Provisioning is not allowed on VCS service '${service.id}': it has no provisioning credential")
        }
        return ProvisioningTarget(service, group, repository)
    }

    // The group goes into the provider's URLs as it is and is not a list entry any more, so its shape is the check:
    // no several segments, `.` or `..`, percent escapes, nor a Bitbucket personal project (`~user`).
    private fun requirePlainGroup(
        group: String,
        sshUrl: String,
    ) {
        if (!GROUP_PATTERN.matches(group)) {
            throw InvalidRequestException("The group '$group' of '$sshUrl' is not a project key or organisation name")
        }
    }

    private companion object {
        // [VcsService.parse] has lowercased the group already.
        val GROUP_PATTERN = "[a-z0-9][a-z0-9._-]*".toRegex()
    }
}
