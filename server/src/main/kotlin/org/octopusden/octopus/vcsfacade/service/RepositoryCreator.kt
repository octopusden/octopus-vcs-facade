package org.octopusden.octopus.vcsfacade.service

import org.octopusden.octopus.vcsfacade.client.common.dto.CreateRepositoryResult
import org.octopusden.octopus.vcsfacade.client.common.dto.RepositoryState
import org.octopusden.octopus.vcsfacade.client.common.dto.RepositoryStatus
import org.octopusden.octopus.vcsfacade.client.common.exception.RepositoryConflictException
import org.octopusden.octopus.vcsfacade.client.common.exception.RepositoryEmptyException
import org.octopusden.octopus.vcsfacade.client.common.exception.RepositoryExistsException

data class CreateRequest(
    val marker: String,
    val branch: String,
    val commitMessage: String?,
    val content: ValidatedZip?,
)

/**
 * Decides a create from what the VCS holds (design D4) and carries it out. It never writes unless the
 * repository is missing or carries the request's marker, never forces, and never deletes: whatever a failure
 * leaves behind stays, so a repeat of the request can finish the work.
 *
 * Nothing from the request is logged or put in an exception message: the messages reach the response body and
 * the request's values are the caller's.
 */
class RepositoryCreator(
    private val pusher: ContentPusher,
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
) {
    fun create(
        provider: ProvisioningProvider,
        group: String,
        repository: String,
        request: CreateRequest,
    ): CreateRepositoryResult {
        val state = provider.getRepositoryState(group, repository)
        return if (state.status == RepositoryStatus.MISSING) {
            createMissing(provider, group, repository, request)
        } else {
            settle(provider, group, repository, request, state)
        }
    }

    // Providers fail with whatever their client throws; any failure of the create call may be a lost race.
    @Suppress("TooGenericExceptionCaught")
    private fun createMissing(
        provider: ProvisioningProvider,
        group: String,
        repository: String,
        request: CreateRequest,
    ): CreateRepositoryResult {
        try {
            provider.createRepository(group, repository, request.marker, request.branch)
        } catch (e: Exception) {
            return settleRace(provider, group, repository, request, e)
        }
        return request.content
            ?.let { push(provider, group, repository, request, it) }
            ?: pushed(request, hasCommits = false)
    }

    /**
     * The provider refused the create, perhaps because the repository appeared meanwhile. Look once more: if it is
     * there now, decide from it as from any existing repository, otherwise the failure is the answer.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun settleRace(
        provider: ProvisioningProvider,
        group: String,
        repository: String,
        request: CreateRequest,
        failure: Exception,
    ): CreateRepositoryResult {
        val raced = try {
            provider.getRepositoryState(group, repository)
        } catch (readFailure: Exception) {
            failure.addSuppressed(readFailure)
            throw failure
        }
        if (raced.status == RepositoryStatus.MISSING) throw failure
        return settle(provider, group, repository, request, raced)
    }

    /**
     * The decision for a repository that exists.
     */
    private fun settle(
        provider: ProvisioningProvider,
        group: String,
        repository: String,
        request: CreateRequest,
        state: RepositoryState,
    ): CreateRepositoryResult =
        when {
            state.marker != request.marker -> throw RepositoryExistsException(
                "The repository exists and does not carry the request's marker",
                state,
            )
            !state.hasCommits -> settleEmpty(provider, group, repository, request, state)
            request.content == null || isOurs(state, request) -> CreateRepositoryResult(created = false, state = state)
            else -> throw RepositoryConflictException(
                "The repository holds content that does not carry the request's marker",
                state,
            )
        }

    // Our marker and nothing pushed yet. A default branch the provider cannot report (null) counts as unknown.
    private fun settleEmpty(
        provider: ProvisioningProvider,
        group: String,
        repository: String,
        request: CreateRequest,
        state: RepositoryState,
    ): CreateRepositoryResult {
        if (state.defaultBranch != null && state.defaultBranch != request.branch) {
            throw RepositoryConflictException("The repository's default branch is not the requested branch", state)
        }
        return request.content
            ?.let { push(provider, group, repository, request, it) }
            ?: CreateRepositoryResult(created = false, state = state)
    }

    // Markers carry no surrounding whitespace (checked on the request), so both are compared exactly.
    private fun isOurs(
        state: RepositoryState,
        request: CreateRequest,
    ) = state.hasCommits && state.rootCommitMarker == request.marker

    /**
     * The `201` for what the request made. What the VCS holds afterwards is not read back: a provider may take a
     * moment to notice a push (Gitea updates its "empty" flag after the push has been acknowledged).
     */
    private fun pushed(
        request: CreateRequest,
        hasCommits: Boolean,
    ) = CreateRepositoryResult(
        created = true,
        state = RepositoryState(
            RepositoryStatus.PRESENT,
            marker = request.marker,
            defaultBranch = request.branch,
            hasCommits = hasCommits,
            rootCommitMarker = request.marker.takeIf { hasCommits },
        ),
    )

    /**
     * Pushes the content as the one root commit and answers `201`. Looking up the target and pushing fail with
     * whatever the provider and the transport throw; all of it but a rejection leaves the repository empty.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun push(
        provider: ProvisioningProvider,
        group: String,
        repository: String,
        request: CreateRequest,
        content: ValidatedZip,
    ): CreateRepositoryResult {
        val commit = CommitSpec(request.branch, ProvisioningMarker.commitMessage(request.commitMessage, request.marker), content)
        try {
            pusher.push(provider.pushTarget(group, repository), commit)
        } catch (rejected: PushRejectedException) {
            // The branch was taken in the meantime: ours finished by another request, or someone else's.
            return settleRejected(provider, group, repository, request, rejected)
        } catch (failed: Exception) {
            // Whatever the cause, the repository stays as it is, empty and marked; a repeat pushes.
            throw RepositoryEmptyException(EMPTY_MESSAGE).also { it.initCause(failed) }
        }
        return pushed(request, hasCommits = true)
    }

    private fun settleRejected(
        provider: ProvisioningProvider,
        group: String,
        repository: String,
        request: CreateRequest,
        rejected: PushRejectedException,
    ): CreateRepositoryResult {
        val now = settledState(provider, group, repository)
        if (now.marker == request.marker && isOurs(now, request)) return CreateRepositoryResult(created = false, state = now)
        // Any refusal by the server ends here, a hook's included: if the repository is still empty after the reads,
        // nothing foreign is there and the push is what failed.
        if (now.status == RepositoryStatus.PRESENT && now.marker == request.marker && !now.hasCommits) {
            throw RepositoryEmptyException(EMPTY_MESSAGE).also { it.initCause(rejected) }
        }
        throw RepositoryConflictException(
            "The push was rejected and the repository holds content that does not carry the request's marker",
            now,
        ).also { it.addSuppressed(rejected) }
    }

    /**
     * The state after a push was refused because the branch exists. The provider may still show the repository as
     * empty for a moment, so an empty answer is read again a few times before it is believed.
     */
    private fun settledState(
        provider: ProvisioningProvider,
        group: String,
        repository: String,
    ): RepositoryState {
        var state = provider.getRepositoryState(group, repository)
        var attempts = 1
        while (state.status == RepositoryStatus.PRESENT && !state.hasCommits && attempts++ < MAX_STATE_READS) {
            pause(STATE_READ_PAUSE_MILLIS)
            state = provider.getRepositoryState(group, repository)
        }
        return state
    }

    companion object {
        private const val EMPTY_MESSAGE = "The repository is there, empty and marked, but its content could not be pushed"
        const val MAX_STATE_READS = 6
        const val STATE_READ_PAUSE_MILLIS = 500L
    }
}
