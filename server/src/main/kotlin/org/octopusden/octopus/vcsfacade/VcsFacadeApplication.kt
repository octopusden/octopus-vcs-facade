package org.octopusden.octopus.vcsfacade

import org.springframework.boot.SpringApplication
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.autoconfigure.data.elasticsearch.ElasticsearchDataAutoConfiguration
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration
import org.springframework.boot.context.properties.ConfigurationPropertiesScan
import org.springframework.scheduling.annotation.EnableScheduling

// No UserDetailsService: Spring Boot would add a generated in-memory user (and log its password), which nothing here uses.
@SpringBootApplication(exclude = [ElasticsearchDataAutoConfiguration::class, UserDetailsServiceAutoConfiguration::class])
@ConfigurationPropertiesScan
@EnableScheduling
class VcsFacadeApplication

fun main(args: Array<String>) {
    SpringApplication.run(VcsFacadeApplication::class.java, *args)
}
