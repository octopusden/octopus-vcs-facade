package org.octopusden.octopus.vcsfacade.security

import org.springframework.boot.autoconfigure.condition.ConditionOutcome
import org.springframework.boot.autoconfigure.condition.SpringBootCondition
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.context.annotation.ConditionContext
import org.springframework.context.annotation.Conditional
import org.springframework.core.type.AnnotatedTypeMetadata

private const val PROVISIONING_ENABLED = "vcs-facade.provisioning.enabled"

/**
 * Loads a bean only when repository provisioning is switched on (`vcs-facade.provisioning.enabled`, missing is off).
 * The value is bound as a boolean, so `true`, `on`, `yes` and `1` all count; a value that is no boolean fails startup.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@Conditional(ProvisioningEnabledCondition::class)
annotation class ConditionalOnProvisioningEnabled

/** The opposite of [ConditionalOnProvisioningEnabled]: exactly one of the two always applies. */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@Conditional(ProvisioningDisabledCondition::class)
annotation class ConditionalOnProvisioningDisabled

internal class ProvisioningEnabledCondition : SpringBootCondition() {
    override fun getMatchOutcome(
        context: ConditionContext,
        metadata: AnnotatedTypeMetadata,
    ): ConditionOutcome = ConditionOutcome(isProvisioningEnabled(context), "$PROVISIONING_ENABLED is true")
}

internal class ProvisioningDisabledCondition : SpringBootCondition() {
    override fun getMatchOutcome(
        context: ConditionContext,
        metadata: AnnotatedTypeMetadata,
    ): ConditionOutcome = ConditionOutcome(!isProvisioningEnabled(context), "$PROVISIONING_ENABLED is false or missing")
}

private fun isProvisioningEnabled(context: ConditionContext): Boolean =
    Binder.get(context.environment).bind(PROVISIONING_ENABLED, Boolean::class.javaObjectType).orElse(false)
