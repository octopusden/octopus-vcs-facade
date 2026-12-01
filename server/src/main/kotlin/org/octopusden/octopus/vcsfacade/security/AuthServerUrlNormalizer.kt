package org.octopusden.octopus.vcsfacade.security

import org.octopusden.cloud.commons.security.config.AuthServerProperties
import org.springframework.beans.factory.config.BeanPostProcessor

/**
 * Trims trailing slashes from `auth-server.url` once it is bound. The library builds the issuer, and the OpenID
 * discovery URL from it, as `url + /realms/ + realm`; a trailing slash would give a double slash that the auth
 * server's issuer never has.
 */
class AuthServerUrlNormalizer : BeanPostProcessor {
    override fun postProcessAfterInitialization(
        bean: Any,
        beanName: String,
    ): Any {
        if (bean is AuthServerProperties) {
            bean.url = bean.url?.takeUnless { it.isBlank() }?.trimEnd('/') ?: bean.url
        }
        return bean
    }
}
