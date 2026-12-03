package org.octopusden.octopus.vcsfacade.service.impl

import org.octopusden.octopus.infrastructure.gitea.client.dto.GiteaBranch
import org.octopusden.octopus.infrastructure.gitea.client.dto.GiteaShortCommit
import org.octopusden.octopus.infrastructure.gitea.client.dto.GiteaTag
import org.octopusden.octopus.vcsfacade.client.common.dto.IndexReport
import org.octopusden.octopus.vcsfacade.client.common.dto.RefType
import org.octopusden.octopus.vcsfacade.client.common.dto.Repository
import org.octopusden.octopus.vcsfacade.config.IndexingEnabledCondition
import org.octopusden.octopus.vcsfacade.document.RepositoryDocument
import org.octopusden.octopus.vcsfacade.document.RepositoryInfoDocument
import org.octopusden.octopus.vcsfacade.dto.GiteaCreateRefEvent
import org.octopusden.octopus.vcsfacade.dto.GiteaDeleteRefEvent
import org.octopusden.octopus.vcsfacade.dto.GiteaPullRequestEvent
import org.octopusden.octopus.vcsfacade.dto.GiteaPushEvent
import org.octopusden.octopus.vcsfacade.dto.VcsServiceType
import org.octopusden.octopus.vcsfacade.service.IndexerService
import org.octopusden.octopus.vcsfacade.service.OpenSearchService
import org.octopusden.octopus.vcsfacade.service.OpenSearchService.Companion.toDocument
import org.octopusden.octopus.vcsfacade.service.OpenSearchService.Companion.toDto
import org.octopusden.octopus.vcsfacade.service.VcsManager
import org.octopusden.octopus.vcsfacade.service.VcsService
import org.octopusden.octopus.vcsfacade.service.impl.GiteaService.Companion.toBranch
import org.octopusden.octopus.vcsfacade.service.impl.GiteaService.Companion.toPullRequest
import org.octopusden.octopus.vcsfacade.service.impl.GiteaService.Companion.toTag
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.context.annotation.Conditional
import org.springframework.core.task.AsyncTaskExecutor
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.util.Date
import java.util.concurrent.Future

@Service
@Conditional(IndexingEnabledCondition::class)
class IndexerServiceImpl(
    private val vcsManager: VcsManager,
    private val openSearchService: OpenSearchService,
    @Qualifier("opensearchIndexScanExecutor") private val opensearchIndexScanExecutor: AsyncTaskExecutor,
    private val distributedLockService: DistributedLockService,
) : IndexerService {
    private fun getIndexingGiteaService(id: String) =
        vcsManager.findVcsServiceById(id)?.let {
            if (it.indexing && it.type == VcsServiceType.GITEA) {
                it as GiteaService
            } else {
                null
            }
        } ?: throw IllegalStateException("There is no configured Gitea service with id '$id' and enabled indexing")

    override fun registerGiteaCreateRefEvent(
        vcsServiceId: String,
        createRefEvent: GiteaCreateRefEvent,
    ) {
        log.trace("=> registerGiteaCreateRefEvent({}, {})", vcsServiceId, createRefEvent)
        val giteaService = getIndexingGiteaService(vcsServiceId)
        val repositoryDocument = giteaService.toRepository(createRefEvent.repository).toDocument(giteaService)
        checkInRepository(repositoryDocument)
        val refDocument = when (createRefEvent.refType.refType) {
            RefType.BRANCH -> GiteaBranch(
                createRefEvent.ref,
                GiteaBranch.PayloadCommit(createRefEvent.sha),
            ).toBranch(repositoryDocument.toDto()).toDocument(repositoryDocument)

            RefType.TAG -> GiteaTag(createRefEvent.ref, GiteaShortCommit(createRefEvent.sha))
                .toTag(
                    repositoryDocument.toDto(),
                ).toDocument(repositoryDocument)
        }
        openSearchService.saveRefs(sequenceOf(refDocument))
        log.trace("<= registerGiteaCreateRefEvent({}, {})", vcsServiceId, createRefEvent)
    }

    override fun registerGiteaDeleteRefEvent(
        vcsServiceId: String,
        deleteRefEvent: GiteaDeleteRefEvent,
    ) {
        log.trace("=> registerGiteaDeleteRefEvent({}, {})", vcsServiceId, deleteRefEvent)
        val giteaService = getIndexingGiteaService(vcsServiceId)
        val repositoryDocument = giteaService.toRepository(deleteRefEvent.repository).toDocument(giteaService)
        checkInRepository(repositoryDocument, deleteRefEvent.refType.refType == RefType.BRANCH)
        val refDocumentId = when (deleteRefEvent.refType.refType) {
            RefType.BRANCH -> GiteaBranch(deleteRefEvent.ref, GiteaBranch.PayloadCommit("unknown"))
                .toBranch(
                    repositoryDocument.toDto(),
                ).toDocument(repositoryDocument)

            RefType.TAG -> GiteaTag(
                deleteRefEvent.ref,
                GiteaShortCommit("unknown"),
            ).toTag(repositoryDocument.toDto()).toDocument(repositoryDocument)
        }.id
        openSearchService.deleteRefsByIds(setOf(refDocumentId))
        log.trace("<= registerGiteaDeleteRefEvent({}, {})", vcsServiceId, deleteRefEvent)
    }

    override fun registerGiteaPushEvent(
        vcsServiceId: String,
        pushEvent: GiteaPushEvent,
    ) {
        log.trace("=> registerGiteaPushEvent({}, {})", vcsServiceId, pushEvent)
        val giteaService = getIndexingGiteaService(vcsServiceId)
        val repositoryDocument = giteaService.toRepository(pushEvent.repository).toDocument(giteaService)
        checkInRepository(repositoryDocument)
        openSearchService.saveCommits(
            pushEvent.commits.asSequence().map {
                // IMPORTANT: commits in push event does not contain all demanded data, so it is required to get it from gitea directly
                giteaService
                    .getCommitWithFiles(repositoryDocument.group, repositoryDocument.name, it.id)
                    .toDocument(repositoryDocument)
            },
        )
        log.trace("<= registerGiteaPushEvent({}, {})", vcsServiceId, pushEvent)
    }

    override fun registerGiteaPullRequestEvent(
        vcsServiceId: String,
        pullRequestEvent: GiteaPullRequestEvent,
    ) {
        log.trace("=> registerGiteaPullRequestEvent({}, {})", vcsServiceId, pullRequestEvent)
        val giteaService = getIndexingGiteaService(vcsServiceId)
        val repositoryDocument = giteaService.toRepository(pullRequestEvent.repository).toDocument(giteaService)
        checkInRepository(repositoryDocument)
        val pullRequestDocument = pullRequestEvent.pullRequest
            .toPullRequest(
                repositoryDocument.toDto(),
                // IMPORTANT: to calculate reviewers approves it is required to get pull request reviews from gitea directly
                giteaService.getPullRequestReviews(
                    repositoryDocument.group,
                    repositoryDocument.name,
                    pullRequestEvent.pullRequest.number,
                ),
            ).toDocument(repositoryDocument)
        openSearchService.savePullRequests(sequenceOf(pullRequestDocument))
        log.trace("<= registerGiteaPullRequestEvent({}, {})", vcsServiceId, pullRequestEvent)
    }

    override fun scheduleRepositoryScan(sshUrl: String) {
        log.trace("=> scheduleRepositoryScan({})", sshUrl)
        checkInRepository(
            Repository(sshUrl.lowercase(), "undefined").toDocument(vcsManager.getVcsServiceForSshUrl(sshUrl)),
            true,
        )
        log.trace("<= scheduleRepositoryScan({})", sshUrl)
    }

    override fun getIndexReport(scanRequired: Boolean?): IndexReport {
        log.trace("=> getIndexReport({})", scanRequired)
        return IndexReport(
            openSearchService.getRepositoriesInfo(scanRequired).map {
                IndexReport.IndexReportRepository(it.repository.sshUrl, it.scanRequired, it.lastScanAt)
            },
        ).also { log.trace("=> getIndexReport({}): {}", scanRequired, it) }
    }

    private fun Repository.toDocument(vcsService: VcsService): RepositoryDocument {
        val (group, repository) = vcsService.parse(sshUrl)
        return RepositoryDocument(vcsService.id, group, repository, sshUrl, link, avatar)
    }

    private fun checkInRepository(
        repositoryDocument: RepositoryDocument,
        rescan: Boolean = false,
    ) {
        openSearchService.findRepositoryInfoById(repositoryDocument.id)?.let {
            if (rescan) {
                openSearchService.saveRepositoriesInfo(sequenceOf(it.apply { scanRequired = true }))
            }
        } ?: openSearchService.saveRepositoriesInfo(sequenceOf(RepositoryInfoDocument(repositoryDocument)))
    }

    @Scheduled(cron = "#{ @opensearchIndexScheduleRepositoriesRescanCron }")
    private fun scheduleRepositoriesRescan() =
        distributedLockService.withLeaderLock {
            try {
                val repositoriesInfo = openSearchService
                    .getRepositoriesInfo()
                    .map {
                        it.apply { scanRequired = true }
                    }.toSet() + vcsManager.vcsServices.filter { it.indexing }.flatMap { vcsService ->
                    vcsService.getRepositories().map { RepositoryInfoDocument(it.toDocument(vcsService)) }
                }
                if (log.isTraceEnabled) {
                    log.trace("Scheduled {} repositories for scan: {}", repositoriesInfo.size, repositoriesInfo)
                } else {
                    log.debug("Scheduled {} repositories for scan", repositoriesInfo.size)
                }
                openSearchService.saveRepositoriesInfo(repositoriesInfo.asSequence())
            } catch (e: Exception) {
                log.error("Unable to schedule repositories for rescan", e)
            }
        } ?: log.trace("Suppress repositories rescan scheduling on non-leader instance")

    private val repositoryScanQueue = mutableMapOf<String, Future<*>>()

    @Scheduled(fixedDelayString = "#{ @opensearchIndexSubmitScheduledRepositoriesScanFixedDelay }")
    private fun submitScheduledRepositoriesScan() =
        distributedLockService.withLeaderLock {
            try {
                repositoryScanQueue.filterValues { it.isDone }.keys.forEach {
                    repositoryScanQueue.remove(it)
                }
                openSearchService.getRepositoriesInfo(scanRequired = true).forEach { info ->
                    repositoryScanQueue.computeIfAbsent(info.repository.id) {
                        opensearchIndexScanExecutor.submit { scan(info.repository) }
                    }
                }
                if (log.isTraceEnabled) {
                    log.trace("{} repositories in scan queue: {}", repositoryScanQueue.size, repositoryScanQueue.keys)
                } else {
                    log.debug("{} repositories in scan queue", repositoryScanQueue.size)
                }
            } catch (e: Exception) {
                log.error("Unable to submit repositories for scan", e)
            }
        } ?: log.trace("Suppress repositories scan submitting on non-leader instance")

    fun scan(repositoryDocument: RepositoryDocument) =
        distributedLockService.withLock(DistributedLockService.repositoryLockKey(repositoryDocument.id)) { isOwner ->
            try {
                val currentInfo = openSearchService.findRepositoryInfoById(repositoryDocument.id)
                if (currentInfo?.scanRequired == false) {
                    log.trace("Skip scan of {}: already indexed by another instance", repositoryDocument.sshUrl)
                    return@withLock
                }
                consumeScanRequest(repositoryDocument)
                val resolved = resolveRepository(repositoryDocument)
                if (resolved != null && resolved.repositoryDocument == repositoryDocument) {
                    indexRepository(resolved, isOwner)
                    ensureOwned(isOwner)
                    markScanCompleted(resolved.repositoryDocument)
                } else {
                    removeRepositoryFromIndex(repositoryDocument, isOwner)
                }
                log.info("Scanning of {} repository completed successfully", repositoryDocument.sshUrl)
            } catch (e: Exception) {
                handleScanFailure(repositoryDocument, e)
            }
        } ?: log.trace("Skip scan of {}: lock not acquired", repositoryDocument.sshUrl)

    private fun resolveRepository(repositoryDocument: RepositoryDocument): ResolvedRepository? {
        val vcsService = vcsManager.findVcsServiceById(repositoryDocument.vcsServiceId) ?: return null
        if (!vcsService.indexing) {
            return null
        }
        val foundRepositoryDocument = vcsService
            .findRepository(repositoryDocument.group, repositoryDocument.name)
            ?.toDocument(vcsService)
            ?: return null
        return ResolvedRepository(vcsService, foundRepositoryDocument)
    }

    private fun indexRepository(
        resolved: ResolvedRepository,
        isOwner: () -> Boolean,
    ) {
        val repository = resolved.repositoryDocument
        val vcsService = resolved.vcsService
        log.debug("Index {} repository refs, commits and pull requests", repository.sshUrl)
        updateRefs(repository, vcsService, isOwner)
        updateCommits(repository, vcsService, isOwner)
        updatePullRequests(repository, vcsService, isOwner)
    }

    private fun updateRefs(
        repository: RepositoryDocument,
        vcsService: VcsService,
        isOwner: () -> Boolean,
    ) {
        log.debug("Update {} repository refs in index", repository.sshUrl)
        val foundRefsIds = openSearchService.findRefsIdsByRepositoryId(repository.id)
        val savedBranchesIds = openSearchService.saveRefs(
            vcsService.getBranches(repository.group, repository.name).map { it.toDocument(repository) },
        )
        val savedTagsIds = saveTags(repository, vcsService)
        if (savedTagsIds != null) {
            ensureOwned(isOwner)
            openSearchService.deleteRefsByIds(foundRefsIds - savedBranchesIds - savedTagsIds)
        } else {
            log.warn(
                "Skip stale refs cleanup for {} repository because tags could not be read",
                repository.sshUrl,
            )
        }
    }

    private fun saveTags(
        repository: RepositoryDocument,
        vcsService: VcsService,
    ): Set<String>? =
        try {
            openSearchService.saveRefs(
                vcsService.getTags(repository.group, repository.name).map { it.toDocument(repository) },
            )
        } catch (e: Exception) {
            log.warn("Failed to get tags for {} repository: {}", repository.sshUrl, e.toString())
            null
        }

    private fun updateCommits(
        repository: RepositoryDocument,
        vcsService: VcsService,
        isOwner: () -> Boolean,
    ) {
        log.debug("Update {} repository commits in index", repository.sshUrl)
        val foundCommitsIds = openSearchService.findCommitsIdsByRepositoryId(repository.id)
        val savedCommitsIds = openSearchService.saveCommits(
            vcsService
                .getBranchesCommitGraph(repository.group, repository.name)
                .map { it.toDocument(repository) },
        )
        ensureOwned(isOwner)
        openSearchService.deleteCommitsByIds(foundCommitsIds - savedCommitsIds)
    }

    private fun updatePullRequests(
        repository: RepositoryDocument,
        vcsService: VcsService,
        isOwner: () -> Boolean,
    ) {
        log.debug("Update {} repository pull requests in index", repository.sshUrl)
        val foundPullRequestsIds = openSearchService.findPullRequestsIdsByRepositoryId(repository.id)
        val savedPullRequestsIds = openSearchService.savePullRequests(
            vcsService.getPullRequests(repository.group, repository.name).map { it.toDocument(repository) },
        )
        ensureOwned(isOwner)
        openSearchService.deletePullRequestsByIds(foundPullRequestsIds - savedPullRequestsIds)
    }

    private fun removeRepositoryFromIndex(
        repositoryDocument: RepositoryDocument,
        isOwner: () -> Boolean,
    ) {
        ensureOwned(isOwner)
        log.debug("Remove {} repository pull-requests from index", repositoryDocument.sshUrl)
        openSearchService.deletePullRequestsByRepositoryId(repositoryDocument.id)
        log.debug("Remove {} repository commits from index", repositoryDocument.sshUrl)
        openSearchService.deleteCommitsByRepositoryId(repositoryDocument.id)
        log.debug("Remove {} repository refs from index", repositoryDocument.sshUrl)
        openSearchService.deleteRefsByRepositoryId(repositoryDocument.id)
        log.debug("Remove {} repository info from index", repositoryDocument.sshUrl)
        openSearchService.deleteRepositoryInfoById(repositoryDocument.id)
    }

    private fun consumeScanRequest(repositoryDocument: RepositoryDocument) {
        log.debug("Consume scan request for {} repository", repositoryDocument.sshUrl)
        val lastScanAt = openSearchService.findRepositoryInfoById(repositoryDocument.id)?.lastScanAt
        openSearchService.saveRepositoriesInfo(
            sequenceOf(RepositoryInfoDocument(repositoryDocument, false, lastScanAt)),
        )
    }

    private fun markScanCompleted(repositoryDocument: RepositoryDocument) {
        log.debug("Complete scan of {} repository", repositoryDocument.sshUrl)
        val current = openSearchService.findRepositoryInfoById(repositoryDocument.id)
        val scanRequired = current?.scanRequired == true
        openSearchService.saveRepositoriesInfo(
            sequenceOf(RepositoryInfoDocument(repositoryDocument, scanRequired, Date())),
        )
    }

    private fun ensureOwned(isOwner: () -> Boolean) {
        if (!isOwner()) {
            throw LockLostException()
        }
    }

    private fun handleScanFailure(
        repositoryDocument: RepositoryDocument,
        e: Exception,
    ) {
        if (e is LockLostException) {
            log.warn("Scan of {} repository aborted: repository lock lost", repositoryDocument.sshUrl)
            openSearchService.saveRepositoriesInfo(sequenceOf(RepositoryInfoDocument(repositoryDocument)))
        } else if (e.isAccessDenied()) {
            log.warn("Scanning of {} repository skipped: access denied", repositoryDocument.sshUrl)
            log.debug("Access denied details for {} repository", repositoryDocument.sshUrl, e)
            openSearchService.saveRepositoriesInfo(
                sequenceOf(RepositoryInfoDocument(repositoryDocument, false, Date())),
            )
        } else {
            log.error("Scanning of ${repositoryDocument.sshUrl} repository ended in failure", e)
            openSearchService.saveRepositoriesInfo(sequenceOf(RepositoryInfoDocument(repositoryDocument)))
        }
    }

    private data class ResolvedRepository(
        val vcsService: VcsService,
        val repositoryDocument: RepositoryDocument,
    )

    private class LockLostException : IllegalStateException("Repository lock lost during scan")

    companion object {
        private val log = LoggerFactory.getLogger(IndexerServiceImpl::class.java)

        private fun Throwable.isAccessDenied() =
            generateSequence(this) { it.cause }.any {
                it.message?.contains("user should have any permission to read repository", ignoreCase = true) == true ||
                    it.message?.contains("permissions of site admin", ignoreCase = true) == true
            }
    }
}
