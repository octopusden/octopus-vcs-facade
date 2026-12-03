package org.octopusden.octopus.vcsfacade.service.impl

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.octopusden.octopus.vcsfacade.client.common.dto.Branch
import org.octopusden.octopus.vcsfacade.client.common.dto.Commit
import org.octopusden.octopus.vcsfacade.client.common.dto.CommitWithFiles
import org.octopusden.octopus.vcsfacade.client.common.dto.PullRequest
import org.octopusden.octopus.vcsfacade.client.common.dto.Repository
import org.octopusden.octopus.vcsfacade.client.common.dto.Tag
import org.octopusden.octopus.vcsfacade.client.common.dto.User
import org.octopusden.octopus.vcsfacade.document.RepositoryDocument
import org.octopusden.octopus.vcsfacade.document.RepositoryInfoDocument
import org.octopusden.octopus.vcsfacade.service.OpenSearchService
import org.octopusden.octopus.vcsfacade.service.VcsManager
import org.octopusden.octopus.vcsfacade.service.VcsService
import org.redisson.api.RLock
import org.redisson.api.RedissonClient
import org.springframework.core.task.AsyncTaskExecutor
import java.util.Date

class IndexerServiceImplTest {
    private lateinit var vcsManager: VcsManager
    private lateinit var openSearchService: OpenSearchService
    private lateinit var vcsService: VcsService
    private lateinit var indexerService: IndexerServiceImpl
    private lateinit var distributedLockService: DistributedLockService
    private lateinit var redissonClient: RedissonClient
    private lateinit var rlock: RLock
    private lateinit var repositoryDocument: RepositoryDocument
    private lateinit var repository: Repository

    @BeforeEach
    fun setUp() {
        vcsManager = mock(VcsManager::class.java)
        openSearchService = mock(OpenSearchService::class.java)
        vcsService = mock(VcsService::class.java)
        redissonClient = mock(RedissonClient::class.java)
        rlock = mock(RLock::class.java)
        doReturn(rlock).`when`(redissonClient).getLock(any<String>())
        doReturn(true).`when`(rlock).tryLock()
        doReturn(true).`when`(rlock).isHeldByCurrentThread()
        doReturn(true).`when`(rlock).isHeldByThread(anyLong())
        distributedLockService = DistributedLockService(redissonClient)
        indexerService = IndexerServiceImpl(
            vcsManager,
            openSearchService,
            mock(AsyncTaskExecutor::class.java),
            distributedLockService,
        )
        repositoryDocument = RepositoryDocument(
            VCS_SERVICE_ID,
            GROUP,
            REPOSITORY,
            SSH_URL,
            LINK,
            null,
        )
        repository = Repository(SSH_URL, LINK)

        doReturn(vcsService).`when`(vcsManager).findVcsServiceById(VCS_SERVICE_ID)
        doReturn(VCS_SERVICE_ID).`when`(vcsService).id
        doReturn(true).`when`(vcsService).indexing
        doReturn(GROUP to REPOSITORY).`when`(vcsService).parse(SSH_URL)
        doReturn(repository).`when`(vcsService).findRepository(GROUP, REPOSITORY)
        doReturn(sequenceOf(Branch("main", "branch-hash", "branch-link", repository)))
            .`when`(vcsService)
            .getBranches(GROUP, REPOSITORY)
        doReturn(sequenceOf(commitWithFiles()))
            .`when`(vcsService)
            .getBranchesCommitGraph(GROUP, REPOSITORY)
        doReturn(emptySequence<PullRequest>()).`when`(vcsService).getPullRequests(GROUP, REPOSITORY)

        doReturn(setOf("branch-id")).`when`(openSearchService).saveRefs(anyArg())
        doReturn(setOf("old-commit")).`when`(openSearchService).findCommitsIdsByRepositoryId(repositoryDocument.id)
        doReturn(setOf("saved-commit")).`when`(openSearchService).saveCommits(anyArg())
        doReturn(emptySet<String>()).`when`(openSearchService).findPullRequestsIdsByRepositoryId(repositoryDocument.id)
        doReturn(emptySet<String>()).`when`(openSearchService).savePullRequests(anyArg())
    }

    @Test
    fun `scan continues when tags cannot be read`() {
        doReturn(setOf("old-branch", "old-tag"))
            .`when`(openSearchService)
            .findRefsIdsByRepositoryId(repositoryDocument.id)
        `when`(vcsService.getTags(GROUP, REPOSITORY)).thenThrow(IllegalStateException("tags failed"))

        indexerService.scan(repositoryDocument)

        verify(openSearchService, times(2)).saveRepositoriesInfo(anyArg())
        verify(openSearchService, times(1)).saveRefs(anyArg())
        verify(openSearchService, never()).deleteRefsByIds(anyArg())
        verify(openSearchService, times(1)).saveCommits(anyArg())
        verify(openSearchService, times(1)).savePullRequests(anyArg())
        verify(openSearchService, times(1)).deleteCommitsByIds(setOf("old-commit"))
    }

    @Test
    fun `scan does not retry repository when access denied`() {
        val savedInfos = captureSavedRepositoryInfos()
        `when`(vcsService.findRepository(GROUP, REPOSITORY)).thenThrow(
            IllegalStateException(
                "user should have any permission to read repository or permissions of site admin",
            ),
        )

        indexerService.scan(repositoryDocument)

        val info = savedInfos.last()
        assertFalse(info.scanRequired)
        assertNotNull(info.lastScanAt)
        verify(openSearchService, never()).saveCommits(anyArg())
        verify(openSearchService, never()).saveRefs(anyArg())
    }

    @Test
    fun `scan marks repository for retry on unexpected error`() {
        val savedInfos = captureSavedRepositoryInfos()
        `when`(vcsService.findRepository(GROUP, REPOSITORY)).thenThrow(IllegalStateException("unexpected"))

        indexerService.scan(repositoryDocument)

        assertTrue(savedInfos.last().scanRequired)
        verify(openSearchService, never()).saveCommits(anyArg())
        verify(openSearchService, never()).saveRefs(anyArg())
    }

    @Test
    fun `scan removes stale refs when tags are read`() {
        doReturn(setOf("branch-id", "tag-id", "stale-id"))
            .`when`(openSearchService)
            .findRefsIdsByRepositoryId(repositoryDocument.id)
        doReturn(setOf("branch-id"))
            .doReturn(setOf("tag-id"))
            .`when`(openSearchService)
            .saveRefs(anyArg())
        doReturn(sequenceOf(Tag("v1", "tag-hash", "tag-link", repository)))
            .`when`(vcsService)
            .getTags(GROUP, REPOSITORY)

        indexerService.scan(repositoryDocument)

        verify(openSearchService, times(1)).deleteRefsByIds(setOf("stale-id"))
        verify(openSearchService, times(1)).saveCommits(anyArg())
        verify(openSearchService, times(1)).savePullRequests(anyArg())
    }

    @Test
    fun `scan skips when repository already indexed by another instance`() {
        doReturn(RepositoryInfoDocument(repositoryDocument, false))
            .`when`(openSearchService)
            .findRepositoryInfoById(repositoryDocument.id)

        indexerService.scan(repositoryDocument)

        verify(openSearchService, never()).saveRepositoriesInfo(anyArg())
        verify(openSearchService, never()).saveCommits(anyArg())
        verify(openSearchService, never()).saveRefs(anyArg())
    }

    @Test
    fun `scan preserves rescan request received during execution`() {
        val savedInfos = captureSavedRepositoryInfos()
        val lastScanAt = Date(1000)
        doReturn(RepositoryInfoDocument(repositoryDocument, true))
            .doReturn(RepositoryInfoDocument(repositoryDocument, false, lastScanAt))
            .doReturn(RepositoryInfoDocument(repositoryDocument, true))
            .`when`(openSearchService)
            .findRepositoryInfoById(repositoryDocument.id)

        indexerService.scan(repositoryDocument)

        val consume = savedInfos[0]
        assertFalse(consume.scanRequired)
        assertEquals(lastScanAt, consume.lastScanAt)

        val complete = savedInfos[1]
        assertTrue(complete.scanRequired)
        assertNotNull(complete.lastScanAt)
    }

    @Test
    fun `scan completes normally with no rescan request`() {
        val savedInfos = captureSavedRepositoryInfos()

        indexerService.scan(repositoryDocument)

        val complete = savedInfos[1]
        assertFalse(complete.scanRequired)
        assertNotNull(complete.lastScanAt)
    }

    @Test
    fun `scan does nothing when lock not acquired`() {
        doReturn(false).`when`(rlock).tryLock()

        indexerService.scan(repositoryDocument)

        verify(openSearchService, never()).saveRepositoriesInfo(anyArg())
        verify(openSearchService, never()).saveCommits(anyArg())
        verify(openSearchService, never()).saveRefs(anyArg())
    }

    @Test
    fun `scan aborts and retries when repository lock is lost`() {
        val savedInfos = captureSavedRepositoryInfos()
        doReturn(false).`when`(rlock).isHeldByThread(anyLong())

        indexerService.scan(repositoryDocument)

        assertTrue(savedInfos.last().scanRequired)
        verify(openSearchService, never()).deleteCommitsByIds(anyArg())
        verify(openSearchService, never()).deleteRefsByIds(anyArg())
        verify(openSearchService, never()).deletePullRequestsByIds(anyArg())
    }

    @Test
    fun `scan uses repository-specific lock keys`() {
        val keys = mutableListOf<String>()
        doAnswer { invocation ->
            keys.add(invocation.arguments[0] as String)
            rlock
        }.`when`(redissonClient).getLock(any<String>())

        val otherRepoDocument = RepositoryDocument(
            "other-service",
            "other-group",
            "other-repo",
            "ssh://other.git",
            "https://other",
            null,
        )
        indexerService.scan(repositoryDocument)
        indexerService.scan(otherRepoDocument)

        assertEquals(2, keys.size)
        assertTrue(keys[0].contains(repositoryDocument.id))
        assertTrue(keys[1].contains(otherRepoDocument.id))
        assertFalse(keys[0] == keys[1])
    }

    private fun captureSavedRepositoryInfos(): MutableList<RepositoryInfoDocument> {
        val savedInfos = mutableListOf<RepositoryInfoDocument>()
        doAnswer { invocation ->
            val sequence = invocation.arguments[0] as Sequence<*>
            savedInfos.addAll(sequence.filterIsInstance<RepositoryInfoDocument>().toList())
            emptySet<String>()
        }.`when`(openSearchService).saveRepositoriesInfo(anyArg())
        return savedInfos
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> anyArg(): T = any<T>() as T

    private fun commitWithFiles() =
        CommitWithFiles(
            Commit(
                "commit-hash",
                "message",
                Date(0),
                User("author"),
                emptyList(),
                "commit-link",
                repository,
            ),
            0,
            emptyList(),
        )

    companion object {
        private const val VCS_SERVICE_ID = "gitea"
        private const val GROUP = "group"
        private const val REPOSITORY = "repository"
        private const val SSH_URL = "ssh://git@example.com/group/repository.git"
        private const val LINK = "https://example.com/group/repository"
    }
}
