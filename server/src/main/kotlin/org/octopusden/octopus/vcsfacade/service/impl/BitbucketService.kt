package org.octopusden.octopus.vcsfacade.service.impl

import org.octopusden.octopus.infrastructure.bitbucket.client.BitbucketClassicClient
import org.octopusden.octopus.infrastructure.bitbucket.client.BitbucketClient
import org.octopusden.octopus.infrastructure.bitbucket.client.BitbucketClientParametersProvider
import org.octopusden.octopus.infrastructure.bitbucket.client.BitbucketCredentialProvider
import org.octopusden.octopus.infrastructure.bitbucket.client.ENTITY_LIMIT
import org.octopusden.octopus.infrastructure.bitbucket.client.createPullRequestWithDefaultReviewers
import org.octopusden.octopus.infrastructure.bitbucket.client.dto.BitbucketBranch
import org.octopusden.octopus.infrastructure.bitbucket.client.dto.BitbucketCommit
import org.octopusden.octopus.infrastructure.bitbucket.client.dto.BitbucketCommitChange
import org.octopusden.octopus.infrastructure.bitbucket.client.dto.BitbucketCreateRepository
import org.octopusden.octopus.infrastructure.bitbucket.client.dto.BitbucketCreateTag
import org.octopusden.octopus.infrastructure.bitbucket.client.dto.BitbucketLinkName
import org.octopusden.octopus.infrastructure.bitbucket.client.dto.BitbucketPullRequest
import org.octopusden.octopus.infrastructure.bitbucket.client.dto.BitbucketPullRequestState
import org.octopusden.octopus.infrastructure.bitbucket.client.dto.BitbucketRepository
import org.octopusden.octopus.infrastructure.bitbucket.client.dto.BitbucketTag
import org.octopusden.octopus.infrastructure.bitbucket.client.dto.BitbucketUser
import org.octopusden.octopus.infrastructure.bitbucket.client.exception.NotFoundException
import org.octopusden.octopus.infrastructure.bitbucket.client.getBranches
import org.octopusden.octopus.infrastructure.bitbucket.client.getCommit
import org.octopusden.octopus.infrastructure.bitbucket.client.getCommitChanges
import org.octopusden.octopus.infrastructure.bitbucket.client.getCommits
import org.octopusden.octopus.infrastructure.bitbucket.client.getRepositories
import org.octopusden.octopus.infrastructure.bitbucket.client.getTag
import org.octopusden.octopus.infrastructure.bitbucket.client.getTags
import org.octopusden.octopus.vcsfacade.client.common.dto.Branch
import org.octopusden.octopus.vcsfacade.client.common.dto.Commit
import org.octopusden.octopus.vcsfacade.client.common.dto.CommitWithFiles
import org.octopusden.octopus.vcsfacade.client.common.dto.CreatePullRequest
import org.octopusden.octopus.vcsfacade.client.common.dto.CreateTag
import org.octopusden.octopus.vcsfacade.client.common.dto.FileChange
import org.octopusden.octopus.vcsfacade.client.common.dto.FileChangeType
import org.octopusden.octopus.vcsfacade.client.common.dto.PullRequest
import org.octopusden.octopus.vcsfacade.client.common.dto.PullRequestReviewer
import org.octopusden.octopus.vcsfacade.client.common.dto.PullRequestStatus
import org.octopusden.octopus.vcsfacade.client.common.dto.Repository
import org.octopusden.octopus.vcsfacade.client.common.dto.RepositoryState
import org.octopusden.octopus.vcsfacade.client.common.dto.RepositoryStatus
import org.octopusden.octopus.vcsfacade.client.common.dto.Tag
import org.octopusden.octopus.vcsfacade.client.common.dto.User
import org.octopusden.octopus.vcsfacade.config.VcsProperties
import org.octopusden.octopus.vcsfacade.dto.HashOrRefOrDate
import org.octopusden.octopus.vcsfacade.service.HistoryTooLongException
import org.octopusden.octopus.vcsfacade.service.RootCommitWalk
import org.octopusden.octopus.vcsfacade.service.VcsService
import org.octopusden.octopus.vcsfacade.service.presentRepositoryState
import org.octopusden.octopus.vcsfacade.service.presentRepositoryStateOfUnknownRoot
import org.octopusden.octopus.vcsfacade.service.readOfFoundRepository
import org.octopusden.octopus.vcsfacade.service.rootMayStayUnknown
import org.slf4j.LoggerFactory
import java.util.Date

class BitbucketService(
    vcsServiceProperties: VcsProperties.Service,
    /**
     * Creates and pushes with the provisioning credential; `null` when the service has none.
     * Tests pass a mock; production takes the default, built from the settings.
     */
    val provisioningClient: BitbucketClient? = createProvisioningClient(vcsServiceProperties),
) : VcsService(vcsServiceProperties) {
    private val client: BitbucketClient = BitbucketClassicClient(object : BitbucketClientParametersProvider {
        override fun getApiUrl(): String = httpUrl

        override fun getAuth() = vcsServiceProperties.getCredentialProvider() as BitbucketCredentialProvider
    })

    override fun getRepositoryState(
        group: String,
        repository: String,
        rootMarkerFor: String?,
    ): RepositoryState {
        log.trace("=> getRepositoryState({}, {})", group, repository)
        val client = checkNotNull(provisioningClient) { "VCS service '$id' has no provisioning credential" }
        val bitbucketRepository = try {
            client.getRepository(group, repository)
        } catch (e: NotFoundException) {
            // also the answer for a project that does not exist
            return RepositoryState(RepositoryStatus.MISSING)
        }
        // Without `until` the provider lists the default branch. An empty repository has no commits to list and
        // answers 404 (or an empty list). The same 404 also comes from a repository that vanished, so it proves
        // nothing alone: the branches below must be empty too before the repository counts as empty.
        val readFirstPage = {
            try {
                client.getCommits(group, repository, mapOf("limit" to ENTITY_LIMIT, "start" to 0))
            } catch (e: NotFoundException) {
                null
            }
        }
        val commitsBeforeBranches = readFirstPage()
        // From here on the repository is known to exist: a "not found" is a failed read, not a missing repository.
        val branches = readOfFoundRepository<NotFoundException, _>(group, repository) {
            client.getBranches(group, repository)
        }
        // A push may have landed between the two reads, so commits that looked absent are read once more.
        val firstPage =
            if (commitsBeforeBranches?.values.isNullOrEmpty() && branches.isNotEmpty()) readFirstPage() else commitsBeforeBranches
        val head = firstPage?.values?.firstOrNull()
        if (head == null && branches.isNotEmpty()) {
            // The default branch is missing (a push to another branch of an empty repository does not create it) and the
            // client cannot read which branch is the default. The repository has commits; its root is unknown.
            return presentRepositoryStateOfUnknownRoot(bitbucketRepository.description)
                .also { log.trace("<= getRepositoryState({}, {}): {}", group, repository, it) }
        }
        val root = firstPage?.takeIf { head != null }?.let { page ->
            try {
                readOfFoundRepository<NotFoundException, _>(group, repository) {
                    RootCommitWalk.find(bitbucketCommitPages(client, group, repository, page))
                }
            } catch (e: HistoryTooLongException) {
                if (!rootMayStayUnknown(rootMarkerFor, bitbucketRepository.description)) throw e
                null
            }
        }
        // The client cannot read the default branch itself; it is named only when a single branch points at the head.
        val defaultBranch = head?.let { h -> branches.singleOrNull { it.latestCommit == h.id } }?.displayId
        return presentRepositoryState(bitbucketRepository.description, defaultBranch, root, hasCommits = head != null)
            .also { log.trace("<= getRepositoryState({}, {}): {}", group, repository, it) }
    }

    override fun createRepository(
        group: String,
        repository: String,
        description: String,
        defaultBranch: String,
    ) {
        val client = checkNotNull(provisioningClient) { "VCS service '$id' has no provisioning credential" }
        client.createRepository(
            group,
            BitbucketCreateRepository(name = repository, defaultBranch = defaultBranch, description = description),
        )
    }

    override fun getCloneUrl(
        group: String,
        repository: String,
    ): String? {
        val client = checkNotNull(provisioningClient) { "VCS service '$id' has no provisioning credential" }
        return client
            .getRepository(group, repository)
            .links.clone
            .firstOrNull { it.name == BitbucketLinkName.HTTP }
            ?.href
    }

    override fun groupExists(group: String): Boolean {
        log.trace("=> groupExists({})", group)
        val client = checkNotNull(provisioningClient) { "VCS service '$id' has no provisioning credential" }
        return try {
            client.getProject(group)
            true
        } catch (e: NotFoundException) {
            false
        }.also { log.trace("<= groupExists({}): {}", group, it) }
    }

    override fun getRepositories(): Sequence<Repository> {
        log.trace("=> getRepositories()")
        return client
            .getRepositories()
            .asSequence()
            .map { it.toRepository() }
            .also { if (log.isTraceEnabled) log.trace("<= getRepositories(): {}", it.toList()) }
    }

    override fun findRepository(
        group: String,
        repository: String,
    ): Repository? {
        log.trace("=> findRepository({}, {})", group, repository)
        return try {
            client.getRepository(group, repository).toRepository()
        } catch (e: NotFoundException) {
            null
        }.also { log.trace("<= findRepository({}, {}): {}", group, repository, it) }
    }

    override fun getBranches(
        group: String,
        repository: String,
    ): Sequence<Branch> {
        log.trace("=> getBranches({}, {})", group, repository)
        return client
            .getBranches(group, repository)
            .asSequence()
            .map {
                it.toBranch(group, repository)
            }.also { if (log.isTraceEnabled) log.trace("<= getBranches({}, {}): {}", group, repository, it.toList()) }
    }

    override fun getTags(
        group: String,
        repository: String,
    ): Sequence<Tag> {
        log.trace("=> getTags({}, {})", group, repository)
        return client
            .getTags(group, repository)
            .asSequence()
            .map {
                it.toTag(group, repository)
            }.also { if (log.isTraceEnabled) log.trace("<= getTags({}, {}): {}", group, repository, it.toList()) }
    }

    override fun createTag(
        group: String,
        repository: String,
        createTag: CreateTag,
    ): Tag {
        log.trace("=> createTag({}, {}, {})", group, repository, createTag)
        return client
            .createTag(
                group,
                repository,
                BitbucketCreateTag(createTag.name, createTag.hashOrRef, createTag.message),
            ).toTag(group, repository)
            .also {
                log.trace("<= createTag({}, {}, {}): {}", group, repository, createTag, it)
            }
    }

    override fun getTag(
        group: String,
        repository: String,
        name: String,
    ): Tag {
        log.trace("=> getTag({}, {}, {})", group, repository, name)
        return client.getTag(group, repository, name).toTag(group, repository).also {
            log.trace("<= getTag({}, {}, {}): {}", group, repository, name, it)
        }
    }

    override fun deleteTag(
        group: String,
        repository: String,
        name: String,
    ) {
        log.trace("=> deleteTag({}, {}, {})", group, repository, name)
        client.deleteTag(group, repository, name)
        log.trace("<= deleteTag({}, {}, {})", group, repository, name)
    }

    override fun getCommits(
        group: String,
        repository: String,
        from: HashOrRefOrDate<String, Date>?,
        toHashOrRef: String,
    ): Sequence<Commit> {
        log.trace("=> getCommits({}, {}, {}, {})", group, repository, from, toHashOrRef)
        val commits = if (from is HashOrRefOrDate.HashOrRefValue) {
            client.getCommits(group, repository, toHashOrRef, from.value)
        } else {
            client.getCommits(group, repository, toHashOrRef, (from as? HashOrRefOrDate.DateValue)?.value)
        }
        return commits.asSequence().map { it.toCommit(group, repository) }.also {
            if (log.isTraceEnabled) {
                log.trace(
                    "<= getCommits({}, {}, {}, {}): {}",
                    group,
                    repository,
                    from,
                    toHashOrRef,
                    it.toList(),
                )
            }
        }
    }

    override fun getCommitsWithFiles(
        group: String,
        repository: String,
        from: HashOrRefOrDate<String, Date>?,
        toHashOrRef: String,
    ): Sequence<CommitWithFiles> {
        log.trace("=> getCommitsWithFiles({}, {}, {}, {})", group, repository, from, toHashOrRef)
        return getCommits(group, repository, from, toHashOrRef)
            .map {
                val fileChanges = getCommitChanges(group, repository, it)
                CommitWithFiles(it, fileChanges.size, fileChanges)
            }.also {
                if (log.isTraceEnabled) {
                    log.trace(
                        "<= getCommitsWithFiles({}, {}, {}, {}): {}",
                        group,
                        repository,
                        from,
                        toHashOrRef,
                        it.toList(),
                    )
                }
            }
    }

    override fun getCommit(
        group: String,
        repository: String,
        hashOrRef: String,
    ): Commit {
        log.trace("=> getCommit({}, {}, {})", group, repository, hashOrRef)
        return client.getCommit(group, repository, hashOrRef).toCommit(group, repository).also {
            log.trace("<= getCommit({}, {}, {}): {}", group, repository, hashOrRef, it)
        }
    }

    override fun getCommitWithFiles(
        group: String,
        repository: String,
        hashOrRef: String,
    ): CommitWithFiles {
        log.trace("=> getCommitWithFiles({}, {}, {})", group, repository, hashOrRef)
        return with(getCommit(group, repository, hashOrRef)) {
            val fileChanges = getCommitChanges(group, repository, this)
            CommitWithFiles(this, fileChanges.size, fileChanges)
        }.also { log.trace("<= getCommitWithFiles({}, {}, {}): {}", group, repository, hashOrRef, it) }
    }

    override fun getBranchesCommitGraph(
        group: String,
        repository: String,
    ): Sequence<CommitWithFiles> {
        TODO("Indexing of BitBucket repositories is not supported yet")
    }

    override fun getPullRequests(
        group: String,
        repository: String,
    ): Sequence<PullRequest> {
        TODO("Indexing of BitBucket repositories is not supported yet")
    }

    override fun createPullRequest(
        group: String,
        repository: String,
        createPullRequest: CreatePullRequest,
    ): PullRequest {
        log.trace("=> createPullRequest({}, {}, {})", group, repository, createPullRequest)
        return client
            .createPullRequestWithDefaultReviewers(
                group,
                repository,
                createPullRequest.sourceBranch,
                createPullRequest.targetBranch,
                createPullRequest.title,
                createPullRequest.description,
            ).toPullRequest(group, repository)
            .also {
                log.trace("<= createPullRequest({}, {}, {}): {}", group, repository, createPullRequest, it)
            }
    }

    override fun getPullRequest(
        group: String,
        repository: String,
        index: Long,
    ): PullRequest {
        log.trace("=> getPullRequest({}, {}, {})", group, repository, index)
        return client.getPullRequest(group, repository, index).toPullRequest(group, repository).also {
            log.trace("<= getPullRequest({}, {}, {}): {}", group, repository, index, it)
        }
    }

    override fun findTags(
        group: String,
        repository: String,
        names: Set<String>,
    ): Sequence<Tag> {
        log.trace("=> findTags({}, {}, {})", group, repository, names)
        return names
            .mapNotNull {
                try {
                    client.getTag(group, repository, it).toTag(group, repository)
                } catch (e: NotFoundException) {
                    null
                }
            }.asSequence()
            .also {
                if (log.isTraceEnabled) log.trace("<= findTags({}, {}, {}): {}", group, repository, names, it.toList())
            }
    }

    override fun findCommits(
        group: String,
        repository: String,
        hashes: Set<String>,
    ): Sequence<Commit> {
        log.trace("=> findCommits({}, {}, {})", group, repository, hashes)
        return hashes
            .mapNotNull {
                try {
                    client.getCommit(group, repository, it).toCommit(group, repository)
                } catch (e: NotFoundException) {
                    null
                }
            }.asSequence()
            .also {
                if (log.isTraceEnabled) log.trace("<= findCommits({}, {}, {}): {}", group, repository, hashes, it.toList())
            }
    }

    override fun findPullRequests(
        group: String,
        repository: String,
        indexes: Set<Long>,
    ): Sequence<PullRequest> {
        log.trace("=> findPullRequests({}, {}, {})", group, repository, indexes)
        return indexes
            .mapNotNull {
                try {
                    client.getPullRequest(group, repository, it).toPullRequest(group, repository)
                } catch (e: NotFoundException) {
                    null
                }
            }.asSequence()
            .also {
                if (log.isTraceEnabled) {
                    log.trace(
                        "<= findPullRequests({}, {}, {}): {}",
                        group,
                        repository,
                        indexes,
                        it.toList(),
                    )
                }
            }
    }

    override fun findBranches(issueKey: String): Sequence<Branch> {
        log.warn("There is no native implementation of findBranches")
        return emptySequence()
    }

    override fun findCommits(issueKey: String): Sequence<Commit> {
        log.trace("=> findCommits({})", issueKey)
        return client
            .getCommits(issueKey)
            .asSequence()
            .map {
                it.toCommit.toCommit(
                    it.repository.project.key
                        .lowercase(),
                    it.repository.slug.lowercase(),
                )
            }.also { if (log.isTraceEnabled) log.trace("<= findCommits({}): {}", issueKey, it.toList()) }
    }

    override fun findCommitsWithFiles(issueKey: String): Sequence<CommitWithFiles> {
        log.trace("=> findCommitsWithFiles({})", issueKey)
        return client
            .getCommits(issueKey)
            .asSequence()
            .map {
                val group = it.repository.project.key
                    .lowercase()
                val repository = it.repository.slug.lowercase()
                val commit = it.toCommit.toCommit(group, repository)
                val fileChanges = getCommitChanges(group, repository, commit)
                CommitWithFiles(commit, fileChanges.size, fileChanges)
            }.also { if (log.isTraceEnabled) log.trace("<= findCommitsWithFiles({}): {}", issueKey, it.toList()) }
    }

    override fun findPullRequests(issueKey: String): Sequence<PullRequest> {
        log.warn("There is no native implementation of findPullRequests")
        return emptySequence()
    }

    private fun getCommitChanges(
        group: String,
        repository: String,
        commit: Commit,
    ): List<FileChange> {
        log.trace("=> getCommitChanges({}, {}, {})", group, repository, commit)
        return client
            .getCommitChanges(group, repository, commit.hash)
            .flatMap {
                val files = mutableListOf(
                    FileChange(
                        when (it.type) {
                            BitbucketCommitChange.BitbucketCommitChangeType.ADD,
                            BitbucketCommitChange.BitbucketCommitChangeType.COPY,
                            BitbucketCommitChange.BitbucketCommitChangeType.MOVE,
                            -> FileChangeType.ADD

                            BitbucketCommitChange.BitbucketCommitChangeType.MODIFY -> FileChangeType.MODIFY

                            BitbucketCommitChange.BitbucketCommitChangeType.DELETE -> FileChangeType.DELETE
                        },
                        it.path.value,
                        "${commit.link}#${it.path.value}",
                    ),
                )
                if (it.type == BitbucketCommitChange.BitbucketCommitChangeType.MOVE) {
                    files.add(FileChange(FileChangeType.DELETE, it.srcPath!!.value, "${commit.link}#${it.srcPath!!.value}"))
                }
                files
            }.also { log.trace("<= getCommitChanges({}, {}, {}): {}", group, repository, commit, it) }
    }

    private fun getRepository(
        project: String,
        repository: String,
        archived: Boolean? = null,
    ) = Repository(
        "$sshUrl/$project/$repository.git",
        "$httpUrl/projects/$project/repos/$repository/browse",
        "$httpUrl/projects/$project/avatar.png?s=48",
        archived,
    )

    private fun BitbucketRepository.toRepository() = getRepository(project.key.lowercase(), slug.lowercase(), archived)

    private fun BitbucketBranch.toBranch(
        project: String,
        repository: String,
    ) = Branch(
        displayId,
        latestCommit,
        "$httpUrl/projects/$project/repos/$repository/browse?at=$displayId",
        this.repository?.toRepository() ?: getRepository(project, repository),
    )

    private fun BitbucketTag.toTag(
        project: String,
        repository: String,
    ) = Tag(
        displayId,
        latestCommit,
        "$httpUrl/projects/$project/repos/$repository/browse?at=$displayId",
        this.repository?.toRepository() ?: getRepository(project, repository),
    )

    private fun BitbucketUser.toUser() = User(name, "$httpUrl/users/$name/avatar.png?s=48")

    private fun BitbucketCommit.toCommit(
        project: String,
        repository: String,
    ) = Commit(
        id,
        message,
        authorTimestamp,
        author.toUser(),
        parents.map { it.id },
        "$httpUrl/projects/$project/repos/$repository/commits/$id",
        getRepository(project, repository),
    )

    private fun BitbucketPullRequest.toPullRequest(
        project: String,
        repository: String,
    ) = author.user.toUser().let { author ->
        PullRequest(
            id,
            title,
            description ?: "",
            author,
            fromRef.displayId,
            toRef.displayId,
            emptyList(),
            reviewers.map { PullRequestReviewer(it.user.toUser(), it.approved) },
            when (state) {
                BitbucketPullRequestState.MERGED -> PullRequestStatus.MERGED
                BitbucketPullRequestState.DECLINED -> PullRequestStatus.DECLINED
                BitbucketPullRequestState.OPEN -> PullRequestStatus.OPEN
            },
            createdDate,
            updatedDate,
            "$httpUrl/projects/$project/repos/$repository/pull-requests/$id/overview",
            toRef.repository?.toRepository() ?: getRepository(project, repository),
        )
    }

    companion object {
        private val log = LoggerFactory.getLogger(BitbucketService::class.java)

        private fun createProvisioningClient(vcsServiceProperties: VcsProperties.Service): BitbucketClient? =
            vcsServiceProperties.provisioning?.takeIf { it.hasCredential }?.let { provisioning ->
                BitbucketClassicClient(object : BitbucketClientParametersProvider {
                    override fun getApiUrl(): String = httpUrlOf(vcsServiceProperties)

                    override fun getAuth() = provisioning.getCredentialProvider(vcsServiceProperties.type) as BitbucketCredentialProvider
                })
            }
    }
}
