package org.octopusden.octopus.vcsfacade

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.octopusden.octopus.infastructure.bitbucket.test.BitbucketTestClient
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.Base64

@EnabledIfSystemProperty(named = "test.profile", matches = "bitbucket")
class VcsFacadeFunctionalTestBitbucket :
    BaseVcsFacadeFunctionalTest(
        TestService.Bitbucket(vcsFacadeHost, vcsExternalHost),
        BitbucketTestClient("http://$vcsHost", BITBUCKET_USER, BITBUCKET_PASSWORD, vcsExternalHost),
    ) {
    override val vcsUser = BITBUCKET_USER
    override val vcsPassword = BITBUCKET_PASSWORD

    override fun vcsCloneUrl(
        group: String,
        repository: String,
    ) = "http://$vcsHost/scm/$group/$repository.git"

    // The repository state cannot name the default branch of an empty repository, so it is asked of Bitbucket itself.
    override fun defaultBranchOf(
        group: String,
        repository: String,
    ): String? {
        val response = HttpClient.newHttpClient().send(
            HttpRequest
                .newBuilder()
                .uri(URI("http://$vcsHost/rest/api/latest/projects/$group/repos/$repository/default-branch"))
                .header("Accept", "application/json")
                .header("Authorization", "Basic " + Base64.getEncoder().encodeToString("$BITBUCKET_USER:$BITBUCKET_PASSWORD".toByteArray()))
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        check(response.statusCode() == 200) {
            "Unable to read the default branch of '$group:$repository': ${response.statusCode()} ${response.body()}"
        }
        return jacksonObjectMapper().readTree(response.body()).path("displayId").textValue()
    }
}
