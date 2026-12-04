package org.octopusden.octopus.vcsfacade.service.impl

import org.octopusden.octopus.vcsfacade.config.IndexingEnabledCondition
import org.redisson.api.RedissonClient
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Conditional
import org.springframework.stereotype.Component

@Component
@Conditional(IndexingEnabledCondition::class)
class DistributedLockService(
    private val redissonClient: RedissonClient,
) {
    fun <T> withLock(
        key: String,
        task: (isOwner: () -> Boolean) -> T,
    ): T? {
        val lock = redissonClient.getLock(key)
        val acquired = try {
            lock.tryLock()
        } catch (e: Exception) {
            log.warn("Failed to acquire lock '{}'", key, e)
            return null
        }
        if (!acquired) {
            log.trace("Skip: lock '{}' is held by another instance", key)
            return null
        }
        try {
            return task { lock.isHeldByThread(Thread.currentThread().threadId()) }
        } finally {
            try {
                if (lock.isHeldByCurrentThread) {
                    lock.unlock()
                }
            } catch (e: Exception) {
                log.warn("Failed to release lock '{}'", key, e)
            }
        }
    }

    fun <T> withLeaderLock(task: () -> T): T? = withLock(LEADER_LOCK_KEY) { task() }

    companion object {
        private val log = LoggerFactory.getLogger(DistributedLockService::class.java)
        const val LEADER_LOCK_KEY = "vcs-facade:indexer:leader"

        fun repositoryLockKey(repositoryId: String) = "vcs-facade:indexer:repository:$repositoryId"
    }
}
