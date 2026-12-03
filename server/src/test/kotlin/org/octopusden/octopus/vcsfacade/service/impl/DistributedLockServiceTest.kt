package org.octopusden.octopus.vcsfacade.service.impl

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.redisson.api.RLock
import org.redisson.api.RedissonClient

class DistributedLockServiceTest {
    private val redissonClient = mock(RedissonClient::class.java)
    private val rlock = mock(RLock::class.java)
    private lateinit var service: DistributedLockService

    @BeforeEach
    fun setUp() {
        doReturn(rlock).`when`(redissonClient).getLock(any<String>())
        doReturn(true).`when`(rlock).isHeldByCurrentThread()
        service = DistributedLockService(redissonClient)
    }

    @Test
    fun executesTaskWhenLockAcquired() {
        doReturn(true).`when`(rlock).tryLock()

        var executed = false
        service.withLeaderLock { executed = true }

        assertTrue(executed)
        verify(rlock).unlock()
    }

    @Test
    fun skipsTaskWhenLockNotAcquired() {
        doReturn(false).`when`(rlock).tryLock()

        var executed = false
        service.withLeaderLock { executed = true }

        assertFalse(executed)
    }

    @Test
    fun doesNotReleaseLockWhenNotAcquired() {
        doReturn(false).`when`(rlock).tryLock()

        service.withLeaderLock { }

        verify(rlock).tryLock()
        verify(rlock, never()).unlock()
    }

    @Test
    fun withLockExecutesTaskByKey() {
        doReturn(true).`when`(rlock).tryLock()

        var executed = false
        service.withLock("test-key") { executed = true }

        assertTrue(executed)
        verify(redissonClient).getLock("test-key")
        verify(rlock).unlock()
    }

    @Test
    fun withLockSkipsTaskWhenLockNotAcquired() {
        doReturn(false).`when`(rlock).tryLock()

        var executed = false
        service.withLock("test-key") { executed = true }

        assertFalse(executed)
        verify(rlock, never()).unlock()
    }

    @Test
    fun releasesLockWhenTaskThrows() {
        doReturn(true).`when`(rlock).tryLock()

        assertThrows(IllegalStateException::class.java) {
            service.withLock("test-key") { throw IllegalStateException("task failed") }
        }

        verify(rlock).unlock()
    }

    @Test
    fun doesNotCallUnlockWhenLockNotHeldByThread() {
        doReturn(true).`when`(rlock).tryLock()
        doReturn(false).`when`(rlock).isHeldByCurrentThread()

        service.withLock("test-key") { }

        verify(rlock, never()).unlock()
    }

    @Test
    fun withLeaderUsesLeaderLockKey() {
        doReturn(true).`when`(rlock).tryLock()

        service.withLeaderLock { }

        verify(redissonClient).getLock(DistributedLockService.LEADER_LOCK_KEY)
    }

    @Test
    fun repositoryLockKeyContainsRepositoryId() {
        val key = DistributedLockService.repositoryLockKey("repo-1")
        assertTrue(key.contains("repo-1"))
        assertTrue(key.contains("vcs-facade:indexer:repository"))
    }

    @Test
    fun withLockReportsOwnership() {
        doReturn(true).`when`(rlock).tryLock()
        doReturn(true).`when`(rlock).isHeldByThread(anyLong())

        var owner = false
        service.withLock("test-key") { isOwner -> owner = isOwner() }

        assertTrue(owner)
        verify(rlock).isHeldByThread(anyLong())
        verify(rlock).unlock()
    }

    @Test
    fun withLockReportsLostOwnership() {
        doReturn(true).`when`(rlock).tryLock()
        doReturn(false).`when`(rlock).isHeldByThread(anyLong())

        var owner = true
        service.withLock("test-key") { isOwner -> owner = isOwner() }

        assertFalse(owner)
        verify(rlock).unlock()
    }
}
