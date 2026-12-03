package org.octopusden.octopus.vcsfacade.service.impl

import org.octopusden.octopus.vcsfacade.config.INDEXING_ENABLED_CONDITION
import org.redisson.api.RedissonClient
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.stereotype.Component

@Component
@ConditionalOnExpression(INDEXING_ENABLED_CONDITION)
class DistributedLockService(
    private val redissonClient: RedissonClient,
) {
    fun <T> withLock(
        key: String,
        task: () -> T,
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
            return task()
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

    fun <T> withLeaderLock(task: () -> T): T? = withLock(LEADER_LOCK_KEY, task)

    companion object {
        private val log = LoggerFactory.getLogger(DistributedLockService::class.java)
        const val LEADER_LOCK_KEY = "vcs-facade:indexer:leader"

        fun repositoryLockKey(repositoryId: String) = "vcs-facade:indexer:repository:$repositoryId"
    }
}
