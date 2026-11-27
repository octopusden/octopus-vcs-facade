package org.octopusden.octopus.vcsfacade.service

/**
 * The commit to push: the whole content as one commit on [branch].
 */
data class CommitSpec(
    val branch: String,
    val message: String,
    val content: ValidatedZip,
)

/**
 * Pushes content to a repository, create-only: the branch must not exist yet, and nothing is forced.
 */
interface ContentPusher {
    /**
     * @throws PushRejectedException when the remote refused the update, for instance because the branch exists
     * @throws PushFailedException when the push could not be carried out (transport or I/O)
     */
    fun push(
        target: PushTarget,
        commit: CommitSpec,
    )
}

class PushRejectedException(
    message: String,
) : RuntimeException(message)

class PushFailedException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
