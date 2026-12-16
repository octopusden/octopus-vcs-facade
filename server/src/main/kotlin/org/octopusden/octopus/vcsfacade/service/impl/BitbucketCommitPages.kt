package org.octopusden.octopus.vcsfacade.service.impl

import org.octopusden.octopus.infrastructure.bitbucket.client.BitbucketClient
import org.octopusden.octopus.infrastructure.bitbucket.client.ENTITY_LIMIT
import org.octopusden.octopus.infrastructure.bitbucket.client.dto.BitbucketCommit
import org.octopusden.octopus.infrastructure.bitbucket.client.dto.BitbucketEntityList
import org.octopusden.octopus.vcsfacade.service.WalkCommit

/**
 * The commits of the default branch, newest first, one provider page after another; a page is requested
 * only when the consumer asks for it. Only a commit without parents keeps its message.
 */
internal fun bitbucketCommitPages(
    client: BitbucketClient,
    group: String,
    repository: String,
    firstPage: BitbucketEntityList<BitbucketCommit>,
) = sequence {
    var page: BitbucketEntityList<BitbucketCommit>? = firstPage
    while (page != null) {
        yield(
            page.values.map { commit ->
                // the message matters only for a root candidate
                WalkCommit(commit.id, commit.parents.map { it.id }, commit.message.takeIf { commit.parents.isEmpty() })
            },
        )
        val start = page.nextPageStart.takeUnless { page?.isLastPage == true }
        page = start?.let { client.getCommits(group, repository, mapOf("limit" to ENTITY_LIMIT, "start" to it)) }
    }
}
