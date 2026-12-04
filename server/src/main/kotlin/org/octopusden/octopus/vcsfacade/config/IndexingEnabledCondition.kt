package org.octopusden.octopus.vcsfacade.config

import org.springframework.context.annotation.Condition
import org.springframework.context.annotation.ConditionContext
import org.springframework.core.type.AnnotatedTypeMetadata

class IndexingEnabledCondition : Condition {
    override fun matches(
        context: ConditionContext,
        metadata: AnnotatedTypeMetadata,
    ): Boolean {
        val environment = context.environment
        val opensearchEnabled =
            environment.getProperty("vcs-facade.opensearch.enabled")?.equals("true", ignoreCase = true) ?: true
        val valkeyEnabled =
            environment.getProperty("valkey.enabled")?.equals("true", ignoreCase = true) ?: false
        return opensearchEnabled && valkeyEnabled
    }
}
