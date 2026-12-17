package org.octopusden.octopus.vcsfacade.client.common.dto

import com.fasterxml.jackson.annotation.JsonIgnoreProperties

/**
 * What a VCS holds for a repository.
 *
 * @property marker the repository description, verbatim, for any repository and not only a provisioned one; an empty
 *   description counts as no marker (`null`). It is an idempotency key, not proof of ownership: anyone who can edit
 *   the description can set or copy it
 * @property defaultBranch the default branch name; `null` when unknown (Bitbucket can report `hasCommits` with this
 *   unknown, when the default branch has no commits while other branches exist)
 * @property hasCommits whether the repository has any commit
 * @property rootCommitMarker the `Provisioning-Marker` trailer of the root commit (the end of the default branch's
 *   first-parent history); `null` when there is no such trailer, or when the root is unknown (see [defaultBranch]),
 *   or in a `409 REPOSITORY_EXISTS` when the history is longer than the root walk reads
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class RepositoryState(
    val status: RepositoryStatus,
    val marker: String? = null,
    val defaultBranch: String? = null,
    val hasCommits: Boolean = false,
    val rootCommitMarker: String? = null,
)
