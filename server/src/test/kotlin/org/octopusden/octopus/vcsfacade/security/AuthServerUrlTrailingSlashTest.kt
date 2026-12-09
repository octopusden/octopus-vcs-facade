package org.octopusden.octopus.vcsfacade.security

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.octopusden.cloud.commons.security.client.AuthServerClient
import org.octopusden.cloud.commons.security.config.AuthServerProperties
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest
import org.springframework.boot.test.mock.mockito.MockBean
import org.springframework.security.oauth2.jwt.BadJwtException
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder
import org.springframework.test.context.ContextConfiguration
import org.springframework.test.util.ReflectionTestUtils
import java.time.Instant
import java.util.Date

/**
 * `auth-server.url` with a trailing slash: the library's issuer, and so the issuer check of the decoder,
 * must still have a single slash before `/realms/`, as the tokens' `iss` has.
 * `AuthServerClient` is a mock here, so its discovery URL is not exercised; it is built from the same
 * `AuthServerProperties.issuerUrl` that is asserted below.
 */
@WebMvcTest(
    properties = [
        "vcs-facade.provisioning.enabled=true",
        "vcs-facade.provisioning.commit-author.name=Provisioner",
        "vcs-facade.provisioning.commit-author.email=provisioner@example.org",
        "auth-server.url=https://auth.example.com/",
        "auth-server.realm=my-realm",
        "octopus-security.roles.ROLE_PROVISIONER=CREATE_REPOSITORIES",
    ],
)
@ContextConfiguration(classes = [ExistingEndpointsTest.WebTestConfig::class])
@MockBean(AuthServerClient::class)
class AuthServerUrlTrailingSlashTest : ExistingEndpointsTest() {
    @Autowired
    private lateinit var authServerProperties: AuthServerProperties

    @Autowired
    private lateinit var jwtDecoder: JwtDecoder

    @Test
    fun `the bound properties give an issuer with a single slash before realms`() {
        assertEquals("https://auth.example.com", authServerProperties.url)
        assertEquals("https://auth.example.com/realms/my-realm", authServerProperties.issuerUrl)
        assertEquals(
            "https://auth.example.com/realms/my-realm/.well-known/openid-configuration",
            authServerProperties.openIdConfigurationUrl,
        )
    }

    @Test
    fun `the decoder accepts the single-slash issuer and rejects the double-slash one`() {
        // The decoder verifies the signature first; swap in a key-based one so only the validators decide.
        val secret = ByteArray(32) { it.toByte() }
        val keyed =
            NimbusJwtDecoder
                .withSecretKey(javax.crypto.spec.SecretKeySpec(secret, "HmacSHA256"))
                .build()
        keyed.setJwtValidator(
            ReflectionTestUtils.getField(
                jwtDecoder,
                "jwtValidator",
            ) as org.springframework.security.oauth2.core.OAuth2TokenValidator<org.springframework.security.oauth2.jwt.Jwt>,
        )

        assertEquals(
            "https://auth.example.com/realms/my-realm",
            keyed.decode(token(secret, "https://auth.example.com/realms/my-realm")).issuer.toString(),
        )
        val ex = assertThrows<BadJwtException> { keyed.decode(token(secret, "https://auth.example.com//realms/my-realm")) }
        assertTrue(ex.message!!.contains("iss"))
    }

    private fun token(
        secret: ByteArray,
        issuer: String,
    ): String =
        SignedJWT(
            JWSHeader(JWSAlgorithm.HS256),
            JWTClaimsSet
                .Builder()
                .issuer(issuer)
                .subject("user")
                .expirationTime(Date.from(Instant.now().plusSeconds(300)))
                .build(),
        ).apply { sign(MACSigner(secret)) }.serialize()
}
