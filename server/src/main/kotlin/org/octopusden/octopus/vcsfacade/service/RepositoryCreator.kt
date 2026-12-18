package org.octopusden.octopus.vcsfacade.service

import org.octopusden.octopus.vcsfacade.client.common.dto.CreateRepositoryResult
import org.octopusden.octopus.vcsfacade.client.common.dto.RepositoryState
import org.octopusden.octopus.vcsfacade.client.common.dto.RepositoryStatus
import org.octopusden.octopus.vcsfacade.client.common.exception.InvalidRequestException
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
        val state = provider.getRepositoryState(group, repository, request.marker)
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
     * there now, decide from it as from any existing repository, otherwise the failure is explained by whether the
     * group is there (see [failMissing]).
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
            provider.getRepositoryState(group, repository, request.marker)
        } catch (readFailure: Exception) {
            throw couldNotCreate(failure).also { it.addSuppressed(readFailure) }
        }
        if (raced.status == RepositoryStatus.MISSING) failMissing(provider, group, failure)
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
            state.marker != request.marker -> throw RepositoryExistsException(EXISTS_MESSAGE, state)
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
     * Pushes the content as the one root commit and answers `201`. The push target is looked up first, and its
     * failures propagate as they are (a repeat would not fix them). A push that fails, be it rejected or lost on
     * the way (perhaps after the provider took it, with only the acknowledgement missing), is settled from what
     * the VCS holds (see [settleFailedPush]).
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
        val target = pushTargetOf(provider, group, repository)
        try {
            pusher.push(target, commit)
        } catch (failed: Exception) {
            return settleFailedPush(provider, group, repository, request, failed)
        }
        return pushed(request, hasCommits = true)
    }

    /**
     * The push failed. A rejection means the branch was taken in the meantime (ours finished by another request,
     * or someone else's); any other failure may have left the commit there all the same. So the state is read, and
     * decides: our commit is a `200`, someone else's content or description a `409`, and a repository still empty
     * after the reads is the push's failure (`502`). If the reads fail too, the state is unknown and the answer is a
     * `500`, with the push failure as its cause.
     */
    private fun settleFailedPush(
        provider: ProvisioningProvider,
        group: String,
        repository: String,
        request: CreateRequest,
        failure: Exception,
    ): CreateRepositoryResult {
        val now = readAfter(failure) { settledState(provider, group, repository, request) }
        val ours = now.status == RepositoryStatus.PRESENT && now.marker == request.marker
        if (ours && isOurs(now, request)) return CreateRepositoryResult(created = false, state = now)
        // Any failure ends here, a hook's refusal included: if the repository is still empty after the reads,
        // nothing foreign is there and the push is what failed.
        if (ours && !now.hasCommits) throw emptyAfter(failure)
        throw conflictAfter(failure, now, ours)
    }

    /**
     * The state after a push failed. The provider may still show the repository as
     * empty for a moment, so an empty answer is read again a few times before it is believed.
     */
    private fun settledState(
        provider: ProvisioningProvider,
        group: String,
        repository: String,
        request: CreateRequest,
    ): RepositoryState {
        var state = provider.getRepositoryState(group, repository, request.marker)
        var attempts = 1
        while (state.status == RepositoryStatus.PRESENT && !state.hasCommits && attempts++ < MAX_STATE_READS) {
            pause(STATE_READ_PAUSE_MILLIS)
            state = provider.getRepositoryState(group, repository, request.marker)
        }
        return state
    }

    companion object {
        const val MAX_STATE_READS = 6
        const val STATE_READ_PAUSE_MILLIS = 500L
    }
}

/**
 * The create failed and the repository is still missing: say why. A group that is not there is the caller's
 * request (400). Otherwise the failure is the provider's; it is wrapped so that a provider's "not found" never
 * answers 404, which clients read as "the repository does not exist".
 */
@Suppress("TooGenericExceptionCaught")
private fun failMissing(
    provider: ProvisioningProvider,
    group: String,
    failure: Exception,
): Nothing {
    val groupExists = try {
        provider.groupExists(group)
    } catch (e: Exception) {
        failure.addSuppressed(e)
        true
    }
    if (!groupExists) throw InvalidRequestException("The project or organisation of the repository does not exist")
    throw couldNotCreate(failure)
}

private fun couldNotCreate(failure: Exception) = IllegalStateException("The repository could not be created", failure)

/**
 * The target of the push. Failures of the lookup are not push failures; they propagate, wrapped unless they
 * already are an [IllegalStateException] (a fixed message of ours), so that a provider's "not found" cannot
 * answer 404.
 */
@Suppress("TooGenericExceptionCaught", "RethrowCaughtException")
private fun pushTargetOf(
    provider: ProvisioningProvider,
    group: String,
    repository: String,
): PushTarget =
    try {
        provider.pushTarget(group, repository)
    } catch (e: IllegalStateException) {
        throw e
    } catch (e: Exception) {
        throw IllegalStateException("The push target of the repository could not be determined", e)
    }

private const val EXISTS_MESSAGE = "The repository exists and does not carry the request's marker"
private const val EMPTY_MESSAGE = "The repository is there, empty and marked, but its content could not be pushed"

private fun emptyAfter(failure: Exception) = RepositoryEmptyException(EMPTY_MESSAGE).also { it.initCause(failure) }

/**
 * Reads the state after a failed push. If the read fails, the state is unknown (the push may have landed), so
 * the answer is a plain failure, not [RepositoryEmptyException]: the push failure stays its cause, with the read
 * failure suppressed. It is an [IllegalStateException], so that a provider's "not found" among the causes cannot
 * answer 404.
 */
@Suppress("TooGenericExceptionCaught")
private fun readAfter(
    failure: Exception,
    read: () -> RepositoryState,
): RepositoryState =
    try {
        read()
    } catch (readFailure: Exception) {
        val outcome = if (failure is PushRejectedException) "was rejected" else "failed"
        throw IllegalStateException("The push $outcome and the state of the repository could not be read", failure)
            .also { it.addSuppressed(readFailure) }
    }

private fun conflictAfter(
    failure: Exception,
    now: RepositoryState,
    ours: Boolean,
): RuntimeException {
    val outcome = if (failure is PushRejectedException) "was rejected" else "failed"
    val conflict = when {
        now.status == RepositoryStatus.MISSING ->
            RepositoryConflictException("The push $outcome and the repository is no longer there", now)
        !ours -> RepositoryExistsException(EXISTS_MESSAGE, now)
        else -> RepositoryConflictException(
            "The push $outcome and the repository holds content that does not carry the request's marker",
            now,
        )
    }
    return conflict.also { it.addSuppressed(failure) }
}
