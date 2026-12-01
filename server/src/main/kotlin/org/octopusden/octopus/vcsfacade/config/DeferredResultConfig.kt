package org.octopusden.octopus.vcsfacade.config

import org.octopusden.cloud.commons.deferred.result.spring.DeferredResultConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import

@Configuration
@ConditionalOnProperty(
    prefix = "deferred-result",
    name = ["enabled"],
    havingValue = "true",
)
@Import(DeferredResultConfiguration::class)
class DeferredResultConfig
