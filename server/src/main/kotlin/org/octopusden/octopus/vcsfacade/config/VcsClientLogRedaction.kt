package org.octopusden.octopus.vcsfacade.config

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.LoggerContextListener
import ch.qos.logback.classic.turbo.TurboFilter
import ch.qos.logback.core.spi.FilterReply
import org.octopusden.octopus.infrastructure.bitbucket.client.BitbucketClient
import org.octopusden.octopus.infrastructure.gitea.client.GiteaClient
import org.slf4j.ILoggerFactory
import org.slf4j.LoggerFactory
import org.slf4j.Marker
import org.slf4j.helpers.MessageFormatter
import org.springframework.beans.factory.config.BeanFactoryPostProcessor
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory
import org.springframework.stereotype.Component

/**
 * Drops the `Authorization` header lines that the Gitea and Bitbucket clients log at DEBUG.
 *
 * Both clients build their own Feign client with a full-level logger that cannot be replaced from outside, so the
 * credentials would otherwise end up in the logs. The clean fix is redaction in external-systems-client itself.
 */
class VcsClientAuthorizationLogFilter : TurboFilter() {
    override fun decide(
        marker: Marker?,
        logger: Logger?,
        level: ch.qos.logback.classic.Level?,
        format: String?,
        params: Array<Any?>?,
        t: Throwable?,
    ): FilterReply {
        if (format == null || logger?.name !in FILTERED_LOGGERS) return FilterReply.NEUTRAL
        // Feign pre-formats the message, but handle the parameterized form as well
        val message = if (params.isNullOrEmpty()) format else MessageFormatter.arrayFormat(format, params).message
        return if (AUTHORIZATION_LINE.containsMatchIn(message)) FilterReply.DENY else FilterReply.NEUTRAL
    }

    private companion object {
        val FILTERED_LOGGERS = setOf(GiteaClient::class.java.name, BitbucketClient::class.java.name)

        // Feign logs each header as "[configKey] Name: value"
        val AUTHORIZATION_LINE = Regex("^(\\[.*?] )?\\s*authorization\\s*:", RegexOption.IGNORE_CASE)
    }
}

/**
 * Registers [VcsClientAuthorizationLogFilter] before any singleton is created, so no client call can log the header
 * unfiltered. Does nothing if the logging system is not logback.
 */
@Component
class VcsClientLogRedaction : BeanFactoryPostProcessor {
    override fun postProcessBeanFactory(beanFactory: ConfigurableListableBeanFactory) {
        register(LoggerFactory.getILoggerFactory())
    }

    companion object {
        /**
         * Adds the filter to the logback context of [loggerFactory] unless it is already there, and a listener that
         * adds it again after the context is reset (a logback reconfiguration clears the turbo filters).
         *
         * The listener is kept first in the context's listener list. `reset()` detaches the appenders, clears the
         * turbo filters and then fires the listeners in order, so another listener running before ours could
         * reattach an appender and log a request while the filter is missing. A listener that is already first is left
         * alone. Otherwise the filter is added again once the listener is in place, because a reset that ran while the
         * listener was out of the list would have cleared the filter without re-adding it.
         */
        fun register(loggerFactory: ILoggerFactory) {
            (loggerFactory as? LoggerContext)?.let { context ->
                addFilter(context)
                moveListenerFirst(context)
                addFilter(context)
            }
        }

        private fun moveListenerFirst(context: LoggerContext) {
            val listeners = context.copyOfListenerList
            if (listeners.firstOrNull() is ReRegisterOnReset) return
            val own = listeners.firstOrNull { it is ReRegisterOnReset } ?: ReRegisterOnReset()
            listeners.forEach { context.removeListener(it) }
            context.addListener(own)
            listeners.filter { it !== own }.forEach { context.addListener(it) }
        }

        private fun addFilter(context: LoggerContext) {
            if (context.turboFilterList.none { it is VcsClientAuthorizationLogFilter }) {
                context.addTurboFilter(VcsClientAuthorizationLogFilter())
            }
        }
    }

    // LoggerContext.reset() clears the turbo filters before it fires onReset, so the filter added here stays
    private class ReRegisterOnReset : LoggerContextListener {
        override fun isResetResistant() = true

        override fun onStart(context: LoggerContext) = Unit

        override fun onReset(context: LoggerContext) = addFilter(context)

        override fun onStop(context: LoggerContext) = Unit

        override fun onLevelChange(
            logger: Logger,
            level: ch.qos.logback.classic.Level,
        ) = Unit
    }
}
