package org.octopusden.octopus.vcsfacade.service

import org.octopusden.octopus.vcsfacade.client.common.dto.RepositoryState
import org.octopusden.octopus.vcsfacade.client.common.dto.RepositoryStatus

/**
 * A commit as the root walk sees it, whichever provider it came from.
 *
 * @property parents the parent ids, first parent first
 * @property message the commit message, kept only for a root candidate (a commit without parents); `null` otherwise
 */
data class WalkCommit(
    val id: String,
    val parents: List<String>,
    val message: String?,
)

/**
 * The history needs more pages than a root walk may read.
 */
class HistoryTooLongException(
    message: String,
) : IllegalStateException(message)

/**
 * Finds the root commit of a history: the end of the first-parent chain from the head.
 */
object RootCommitWalk {
    /**
     * The most pages of the history a walk reads, the first one included.
     */
    const val MAX_HISTORY_PAGES = 100

    /**
     * @param pages the history in pages, newest first, the head first of all; read lazily, and no page is
     *   requested once the chain has ended
     * @param maxPages the most pages to pull from [pages], the first one included
     * @return the root commit, or `null` when the history is empty
     * @throws HistoryTooLongException when the chain needs more than [maxPages] pages
     * @throws IllegalStateException when the pages end before the chain does
     */
    fun find(
        pages: Sequence<List<WalkCommit>>,
        maxPages: Int = MAX_HISTORY_PAGES,
    ): WalkCommit? {
        val iterator = pages.iterator()
        if (!iterator.hasNext()) return null
        var pulled = 1
        val first = iterator.next()
        val head = first.firstOrNull() ?: return null
        val known = HashMap<String, WalkCommit>()
        first.forEach { known.putIfAbsent(it.id, it) }
        val visited = HashSet<String>()
        var current = head
        while (true) {
            check(visited.add(current.id)) { "Commit '${current.id}' is its own ancestor" }
            val parentId = current.parents.firstOrNull() ?: return current
            while (parentId !in known) {
                if (pulled >= maxPages) {
                    throw HistoryTooLongException(
                        "The default branch history is longer than $maxPages pages; the root commit was not looked for further",
                    )
                }
                check(iterator.hasNext()) { "The history ended before parent '$parentId' of '${current.id}' was found" }
                pulled++
                val page = iterator.next()
                check(page.isNotEmpty()) { "The history ended before parent '$parentId' of '${current.id}' was found" }
                page.forEach { known.putIfAbsent(it.id, it) }
            }
            current = known.getValue(parentId)
        }
    }
}

/**
 * The state of a repository the provider found.
 *
 * @param description the repository description, verbatim; empty counts as none
 * @param root the root commit of the default branch, `null` when there are no commits or the history is too long
 *   to read it
 * @param hasCommits whether the default branch has commits; defaults to whether a [root] was found, so it is
 *   given when the root was not found though there are commits
 */
fun presentRepositoryState(
    description: String?,
    defaultBranch: String?,
    root: WalkCommit?,
    hasCommits: Boolean = root != null,
) = RepositoryState(
    RepositoryStatus.PRESENT,
    marker = description?.takeIf { it.isNotEmpty() },
    defaultBranch = defaultBranch,
    hasCommits = hasCommits,
    rootCommitMarker = root?.let { it.message?.let { message -> ProvisioningMarker.parse(message) } },
)

/**
 * The state of a repository that has commits whose root is unknown: Bitbucket's default branch cannot be read, and here
 * it has no commits while other branches exist (a push created another branch in an empty repository). The repository is
 * not empty, so nothing may be pushed to it, but there is no root to take a marker from and no default branch to name.
 *
 * @param description the repository description, verbatim; empty counts as none
 */
fun presentRepositoryStateOfUnknownRoot(description: String?) =
    RepositoryState(
        RepositoryStatus.PRESENT,
        marker = description?.takeIf { it.isNotEmpty() },
        defaultBranch = null,
        hasCommits = true,
        rootCommitMarker = null,
    )

/**
 * Whether a read for [rootMarkerFor] may leave the root commit unknown when the history is longer than the walk
 * reads: the description is not exactly the marker, so the repository is not ours by its description anyway.
 */
internal fun rootMayStayUnknown(
    rootMarkerFor: String?,
    description: String?,
) = rootMarkerFor != null && description != rootMarkerFor

/**
 * Runs a read made after the provider has already found the repository. A provider "not found" ([E]) there means
 * the repository vanished or became unreadable mid-read: that is a failed read, never a missing repository.
 */
internal inline fun <reified E : Exception, T> readOfFoundRepository(
    group: String,
    repository: String,
    read: () -> T,
): T =
    runCatching(read).getOrElse {
        throw if (it is E) {
            IllegalStateException("Repository '$group/$repository' was found but could not be read: ${it.message}", it)
        } else {
            it
        }
    }
