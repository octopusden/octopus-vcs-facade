package org.octopusden.octopus.vcsfacade.security

import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.octopusden.cloud.commons.security.client.AuthServerClient
import org.octopusden.cloud.commons.security.client.dto.UserInfo
import org.octopusden.octopus.infrastructure.gitea.client.GiteaClient
import org.octopusden.octopus.vcsfacade.config.VcsProperties.Service.Provisioning
import org.octopusden.octopus.vcsfacade.dto.VcsServiceType
import org.octopusden.octopus.vcsfacade.service.RepositoryCreator
import org.octopusden.octopus.vcsfacade.service.VcsManager
import org.octopusden.octopus.vcsfacade.service.impl.GiteaService
import org.octopusden.octopus.vcsfacade.service.serviceProperties
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration
import org.springframework.boot.autoconfigure.security.servlet.SecurityFilterAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.MultipartAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration
import org.springframework.boot.test.mock.mockito.MockBean
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import java.io.ByteArrayOutputStream

/**
 * Provisioning on, on a real servlet container, with the auth server and the VCS replaced by mocks: the upload limits
 * and what Tomcat does with a body it does not read are the container's, which MockMvc does not do. The tokens are
 * `provisioner` (has the permission) and `stranger` (has not). [CREDENTIAL_URL] is on a Gitea service with a provisioning credential,
 * [NO_CREDENTIAL_URL] on one without.
 */
@ImportAutoConfiguration(
    ServletWebServerFactoryAutoConfiguration::class,
    DispatcherServletAutoConfiguration::class,
    WebMvcAutoConfiguration::class,
    HttpMessageConvertersAutoConfiguration::class,
    JacksonAutoConfiguration::class,
    MultipartAutoConfiguration::class,
    SecurityAutoConfiguration::class,
    SecurityFilterAutoConfiguration::class,
)
abstract class RealTomcatProvisioningTest {
    @LocalServerPort
    protected var port = 0

    @MockBean
    protected lateinit var vcsManager: VcsManager

    /** Stands in for the create itself, so no request here reaches a VCS. */
    @MockBean
    protected lateinit var creator: RepositoryCreator

    @MockBean
    private lateinit var authServerClient: AuthServerClient

    @MockBean
    private lateinit var jwtDecoder: JwtDecoder

    /** Answers the tokens and serves the two Gitea services; call before each request. */
    protected fun stubAuthAndService(serveService: Boolean = true) {
        doAnswer {
            Jwt
                .withTokenValue(it.getArgument(0))
                .header("alg", "none")
                .subject("u")
                .build()
        }.`when`(jwtDecoder).decode(anyString())
        `when`(authServerClient.getUserInfo("provisioner")).thenReturn(UserInfo(listOf("PROVISIONER"), emptyList()))
        `when`(authServerClient.getUserInfo("stranger")).thenReturn(UserInfo(listOf("SOMETHING_ELSE"), emptyList()))
        val service = GiteaService(
            serviceProperties(VcsServiceType.GITEA, Provisioning(token = "t")),
            mock(GiteaClient::class.java),
        )
        val noCredentialService = GiteaService(
            serviceProperties(VcsServiceType.GITEA, null, sshUrl = NO_CREDENTIAL_SSH_URL),
            mock(GiteaClient::class.java),
        )
        if (serveService) {
            `when`(vcsManager.getVcsServiceForSshUrl(anyString())).thenReturn(service)
            `when`(vcsManager.getVcsServiceForSshUrl(NO_CREDENTIAL_URL)).thenReturn(noCredentialService)
        }
    }

    /** A multipart body with `marker`, `branch` and `content` (a file part when [filename] is given). */
    protected fun multipartBody(
        content: ByteArray,
        filename: String? = "content.zip",
    ): ByteArray =
        ByteArrayOutputStream()
            .apply {
                fun text(value: String) = write(value.toByteArray(Charsets.ISO_8859_1))
                listOf("marker" to "m-1", "branch" to "main").forEach { (name, value) ->
                    text("--$BOUNDARY\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n")
                }
                val fileAttribute = filename?.let { "; filename=\"$it\"" }.orEmpty()
                text("--$BOUNDARY\r\nContent-Disposition: form-data; name=\"content\"$fileAttribute\r\n")
                text("Content-Type: application/zip\r\n\r\n")
                write(content)
                text("\r\n--$BOUNDARY--\r\n")
            }.toByteArray()

    protected companion object {
        const val BOUNDARY = "test-boundary"
        const val NO_CREDENTIAL_SSH_URL = "ssh://git@nocredential.example.org"
        const val CREDENTIAL_URL = "ssh://git@gitea.example.org/team-a/repo.git"
        const val NO_CREDENTIAL_URL = "$NO_CREDENTIAL_SSH_URL/team-a/repo.git"
    }
}
