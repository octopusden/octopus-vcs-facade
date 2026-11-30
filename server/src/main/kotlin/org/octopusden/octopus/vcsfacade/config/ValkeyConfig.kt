package org.octopusden.octopus.vcsfacade.config

import org.redisson.Redisson
import org.redisson.api.RedissonClient
import org.redisson.config.Config
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration
@ConditionalOnProperty(
    prefix = "valkey",
    name = ["enabled"],
    havingValue = "true",
)
class ValkeyConfig {
    @ConfigurationProperties("valkey")
    data class ValkeyProperties(
        val host: String = "localhost",
        val port: Int = 6379,
        val username: String? = null,
        val password: String? = null,
        val database: Int = 0,
        val connectionPoolSize: Int = 16,
        val connectionMinimumIdleSize: Int = 4,
    )

    @Bean(destroyMethod = "shutdown")
    fun redissonClient(properties: ValkeyProperties): RedissonClient {
        val config = buildConfig(properties)
        return Redisson.create(config)
    }

    private fun buildConfig(properties: ValkeyProperties): Config {
        val config = Config()
            .setUsername(properties.username)
            .setPassword(properties.password)
        config
            .useSingleServer()
            .setAddress(address(properties.host, properties.port))
            .setDatabase(properties.database)
            .setConnectionPoolSize(properties.connectionPoolSize)
            .setConnectionMinimumIdleSize(properties.connectionMinimumIdleSize)
        return config
    }

    private fun address(
        host: String,
        port: Int,
    ): String {
        val node = "$host:$port"
        return if (node.contains("://")) node else "valkey://$node"
    }
}
