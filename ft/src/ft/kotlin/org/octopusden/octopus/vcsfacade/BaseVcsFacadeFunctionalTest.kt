package org.octopusden.octopus.vcsfacade

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.revwalk.RevCommit
import org.eclipse.jgit.transport.RefSpec
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider
import org.eclipse.jgit.treewalk.TreeWalk
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import org.octopusden.octopus.infrastructure.common.test.TestClient
import org.octopusden.octopus.vcsfacade.client.common.dto.CreatePullRequest
import org.octopusden.octopus.vcsfacade.client.common.dto.CreateRepositoryResult
import org.octopusden.octopus.vcsfacade.client.common.dto.CreateTag
import org.octopusden.octopus.vcsfacade.client.common.dto.RepositoryState
import org.octopusden.octopus.vcsfacade.client.common.dto.RepositoryStatus
import org.octopusden.octopus.vcsfacade.client.common.dto.SearchIssuesInRangesRequest
import org.octopusden.octopus.vcsfacade.client.common.exception.InvalidContentException
import org.octopusden.octopus.vcsfacade.client.common.exception.InvalidRequestException
import org.octopusden.octopus.vcsfacade.client.common.exception.RepositoryConflictException
import org.octopusden.octopus.vcsfacade.client.common.exception.RepositoryExistsException
import org.octopusden.octopus.vcsfacade.client.common.exception.TargetNotAllowedException
import org.octopusden.octopus.vcsfacade.client.impl.ClassicVcsFacadeClient
import org.octopusden.octopus.vcsfacade.client.impl.VcsFacadeClientParametersProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Date

abstract class BaseVcsFacadeFunctionalTest(
    testService: TestService,
    testClient: TestClient,
) : BaseVcsFacadeTestExtended(testService, testClient) {
    override fun getRepository(sshUrl: String) = client.getRepository(sshUrl)

    override fun createPullRequest(
        sshUrl: String,
        createPullRequest: CreatePullRequest,
    ) = client.createPullRequest(sshUrl, createPullRequest)

    override fun getCommits(
        sshUrl: String,
        fromHashOrRef: String?,
        fromDate: Date?,
        toHashOrRef: String,
    ) = client.getCommits(sshUrl, fromHashOrRef, fromDate, toHashOrRef)

    override fun getCommitsWithFiles(
        sshUrl: String,
        fromHashOrRef: String?,
        fromDate: Date?,
        toHashOrRef: String,
        commitFilesLimit: Int?,
    ) = client.getCommitsWithFiles(sshUrl, fromHashOrRef, fromDate, toHashOrRef, commitFilesLimit)

    override fun getCommit(
        sshUrl: String,
        hashOrRef: String,
    ) = client.getCommit(sshUrl, hashOrRef)

    override fun getCommitWithFiles(
        sshUrl: String,
        hashOrRef: String,
        commitFilesLimit: Int?,
    ) = client.getCommitWithFiles(sshUrl, hashOrRef, commitFilesLimit)

    override fun getIssuesFromCommits(
        sshUrl: String,
        fromHashOrRef: String?,
        fromDate: Date?,
        toHashOrRef: String,
    ) = client.getIssuesFromCommits(sshUrl, fromHashOrRef, fromDate, toHashOrRef)

    override fun getTags(
        sshUrl: String,
        names: Set<String>?,
    ) = client.getTags(sshUrl, names)

    override fun createTag(
        sshUrl: String,
        createTag: CreateTag,
    ) = client.createTag(sshUrl, createTag)

    override fun getTag(
        sshUrl: String,
        name: String,
    ) = client.getTag(sshUrl, name)

    override fun deleteTag(
        sshUrl: String,
        name: String,
    ) = client.deleteTag(sshUrl, name)

    override fun searchIssuesInRanges(searchRequest: SearchIssuesInRangesRequest) = client.searchIssuesInRanges(searchRequest)

    override fun findByIssueKeys(issueKeys: Set<String>) = client.findByIssueKeys(issueKeys)

    override fun findBranchesByIssueKeys(issueKeys: Set<String>) = client.findBranchesByIssueKeys(issueKeys)

    override fun findCommitsByIssueKeys(issueKeys: Set<String>) = client.findCommitsByIssueKeys(issueKeys)

    override fun findCommitsWithFilesByIssueKeys(
        issueKeys: Set<String>,
        commitFilesLimit: Int?,
    ) = client.findCommitsWithFilesByIssueKeys(issueKeys, commitFilesLimit)

    override fun findPullRequestsByIssueKeys(issueKeys: Set<String>) = client.findPullRequestsByIssueKeys(issueKeys)

    // <editor-fold defaultstate="collapsed" desc="repository provisioning reads">
    // Existing endpoints stay open with provisioning on: every other test of this class calls them without a token.

    @Test
    fun groupExistsTest() {
        Assertions.assertTrue(provisioningClient.getGroupExistence(testService.sshUrl(GROUP, REPOSITORY)).exists)
    }

    @Test
    fun groupMissingTest() {
        Assertions.assertFalse(provisioningClient.getGroupExistence(testService.sshUrl(ABSENT_GROUP, "repository")).exists)
    }

    @Test
    fun repositoryStatePresentTest() {
        val state = provisioningClient.getRepositoryState(testService.sshUrl(GROUP, REPOSITORY))
        Assertions.assertEquals(RepositoryStatus.PRESENT, state.status)
        Assertions.assertTrue(state.hasCommits)
        Assertions.assertFalse(state.defaultBranch.isNullOrBlank())
    }

    @Test
    fun repositoryStateMissingRepositoryTest() {
        val state = provisioningClient.getRepositoryState(testService.sshUrl(GROUP, "absent-repository"))
        Assertions.assertEquals(RepositoryStatus.MISSING, state.status)
        Assertions.assertFalse(state.hasCommits)
    }

    @Test
    fun repositoryStateMissingGroupTest() {
        val state = provisioningClient.getRepositoryState(testService.sshUrl(ABSENT_GROUP, "repository"))
        Assertions.assertEquals(RepositoryStatus.MISSING, state.status)
    }

    @Test
    fun provisioningOutsideAllowListTest() {
        val sshUrl = testService.sshUrl(FORBIDDEN_GROUP, "repository")
        Assertions.assertThrows(TargetNotAllowedException::class.java) { provisioningClient.getGroupExistence(sshUrl) }
        Assertions.assertThrows(TargetNotAllowedException::class.java) { provisioningClient.getRepositoryState(sshUrl) }
        PROVISIONING_PATHS.forEach { path ->
            val response = httpGet(path, sshUrl, ProvisioningTestAuth.withPermission())
            Assertions.assertEquals(403, response.statusCode(), "$path: ${response.body()}")
            Assertions.assertTrue(response.body().contains("TARGET_NOT_ALLOWED"), "$path: ${response.body()}")
        }
    }

    @Test
    fun provisioningWithoutTokenTest() {
        PROVISIONING_PATHS.forEach { path ->
            val response = httpGet(path, testService.sshUrl(GROUP, REPOSITORY), null)
            Assertions.assertEquals(401, response.statusCode(), "$path: ${response.body()}")
        }
    }

    @Test
    fun provisioningWithoutPermissionTest() {
        PROVISIONING_PATHS.forEach { path ->
            val response = httpGet(path, testService.sshUrl(GROUP, REPOSITORY), ProvisioningTestAuth.withoutPermission())
            Assertions.assertEquals(403, response.statusCode(), "$path: ${response.body()}")
        }
    }

    @Test
    fun existingEndpointStaysOpenTest() {
        // Through the client without a token, which also waits out a deferred (202) answer.
        val sshUrl = testService.sshUrl(GROUP, REPOSITORY)
        Assertions.assertEquals(sshUrl, client.getRepository(sshUrl).sshUrl)
    }

    private fun httpGet(
        path: String,
        sshUrl: String,
        token: String?,
    ): HttpResponse<String> =
        HttpClient.newHttpClient().send(
            HttpRequest
                .newBuilder()
                .uri(URI("http://$vcsFacadeHost$path?sshUrl=${URLEncoder.encode(sshUrl, StandardCharsets.UTF_8)}"))
                .header("Accept", "application/json")
                .also { builder -> token?.let { builder.header("Authorization", "Bearer $it") } }
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="repository provisioning create checks">
    // Every rejection below must leave the repository missing.

    @Test
    fun createWithoutBranchTest() {
        val name = "create-no-branch"
        val response = httpCreate(testService.sshUrl(GROUP, name), ProvisioningTestAuth.withPermission(), mapOf("marker" to "m-1"))
        assertRejected(response, 400, "INVALID_REQUEST")
        assertNothingCreated(name)
    }

    @Test
    fun createWithInvalidMarkerTest() {
        val name = "create-bad-marker"
        val sshUrl = testService.sshUrl(GROUP, name)
        listOf("line one\nline two", " padded", "", "m".repeat(256)).forEach { marker ->
            Assertions.assertThrows(InvalidRequestException::class.java) { provisioningClient.createRepository(sshUrl, marker, "main") }
        }
        Assertions.assertThrows(InvalidRequestException::class.java) { provisioningClient.createRepository(sshUrl, "m-1", " ") }
        assertNothingCreated(name)
    }

    @Test
    fun createWithInvalidZipTest() {
        val name = "create-bad-zip"
        val sshUrl = testService.sshUrl(GROUP, name)
        listOf(
            zipOf(".git/config" to REGULAR),
            zipOf("a/.git/HEAD" to REGULAR),
            zipOf("../outside.txt" to REGULAR),
            "not a zip".toByteArray(),
        ).forEach { zip ->
            Assertions.assertThrows(
                InvalidContentException::class.java,
            ) { provisioningClient.createRepository(sshUrl, "m-1", "main", null, zip) }
        }
        assertNothingCreated(name)
    }

    @Test
    fun createWithUploadOverTheLimitTest() {
        // The limit is `vcs-facade.provisioning.max-content-size` in ft/docker/application-vcs-facade.yml (1MB).
        val name = "create-too-large"
        val sshUrl = testService.sshUrl(GROUP, name)
        val tooLarge = ByteArray(TOO_LARGE_BYTES) { 'a'.code.toByte() }
        val response = httpCreate(sshUrl, ProvisioningTestAuth.withPermission(), mapOf("marker" to "m-1", "branch" to "main"), tooLarge)
        assertRejected(response, 413, "INVALID_CONTENT")
        Assertions.assertThrows(
            InvalidContentException::class.java,
        ) { provisioningClient.createRepository(sshUrl, "m-1", "main", null, tooLarge) }
        assertNothingCreated(name)
    }

    @Test
    fun createOutsideAllowListTest() {
        val sshUrl = testService.sshUrl(FORBIDDEN_GROUP, "repository")
        Assertions.assertThrows(TargetNotAllowedException::class.java) { provisioningClient.createRepository(sshUrl, "m-1", "main") }
        // The allow-list answers before the request is looked at.
        assertRejected(httpCreate(sshUrl, ProvisioningTestAuth.withPermission(), mapOf("marker" to " bad")), 403, "TARGET_NOT_ALLOWED")
    }

    @Test
    fun createWithoutTokenOrPermissionTest() {
        val sshUrl = testService.sshUrl(GROUP, "create-no-access")
        val parts = mapOf("marker" to "m-1", "branch" to "main")
        Assertions.assertEquals(401, httpCreate(sshUrl, null, parts).statusCode())
        Assertions.assertEquals(403, httpCreate(sshUrl, ProvisioningTestAuth.withoutPermission(), parts).statusCode())
        assertNothingCreated("create-no-access")
    }

    private fun assertNothingCreated(name: String) =
        Assertions.assertEquals(RepositoryStatus.MISSING, provisioningClient.getRepositoryState(testService.sshUrl(GROUP, name)).status)

    private fun assertRejected(
        response: HttpResponse<String>,
        status: Int,
        errorCode: String,
    ) {
        Assertions.assertEquals(status, response.statusCode(), response.body())
        Assertions.assertTrue(response.body().contains("\"errorCode\":\"$errorCode\""), response.body())
    }

    /** A zip with one entry per name, the content `content of <name>` and the Unix mode given. */
    private fun zipOf(vararg entries: Pair<String, Int>): ByteArray =
        zipOfContents(*entries.map { (name, mode) -> Triple(name, mode, "content of $name") }.toTypedArray())

    /** A zip with one entry per (name, Unix mode, content); a symlink entry holds its target as the content. */
    private fun zipOfContents(vararg entries: Triple<String, Int, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipArchiveOutputStream(out).use { zip ->
            entries.forEach { (name, mode, content) ->
                zip.putArchiveEntry(ZipArchiveEntry(name).apply { unixMode = mode })
                zip.write(content.toByteArray())
                zip.closeArchiveEntry()
            }
        }
        return out.toByteArray()
    }

    /** A raw multipart POST: `sshUrl` in the query, the text parts, and `content` as a file part when given. */
    private fun httpCreate(
        sshUrl: String,
        token: String?,
        parts: Map<String, String>,
        content: ByteArray? = null,
    ): HttpResponse<String> {
        val body = ByteArrayOutputStream()

        fun write(text: String) = body.write(text.toByteArray(StandardCharsets.UTF_8))
        parts.forEach { (name, value) -> write("--$BOUNDARY\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n") }
        content?.let {
            write("--$BOUNDARY\r\nContent-Disposition: form-data; name=\"content\"; filename=\"content.zip\"\r\n")
            write("Content-Type: application/zip\r\n\r\n")
            body.write(it)
            write("\r\n")
        }
        write("--$BOUNDARY--\r\n")
        return HttpClient.newHttpClient().send(
            HttpRequest
                .newBuilder()
                .uri(URI("http://$vcsFacadeHost/rest/api/2/repository?sshUrl=${URLEncoder.encode(sshUrl, StandardCharsets.UTF_8)}"))
                .header("Accept", "application/json")
                .header("Content-Type", "multipart/form-data; boundary=$BOUNDARY")
                .also { builder -> token?.let { builder.header("Authorization", "Bearer $it") } }
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
    }
    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="repository provisioning create">
    // Each test has a repository of its own. What a create pushed is read back with a clone, through the URL the test runner reaches the VCS by.

    /** The URL of the repository for a clone from the test runner. */
    protected abstract fun vcsCloneUrl(
        group: String,
        repository: String,
    ): String

    protected abstract val vcsUser: String

    protected abstract val vcsPassword: String

    /** The default branch of a repository, also when it is empty. */
    protected open fun defaultBranchOf(
        group: String,
        repository: String,
    ): String? = provisioningClient.getRepositoryState(testService.sshUrl(group, repository)).defaultBranch

    @Test
    fun createWithContentTest() {
        val name = "create-with-content"
        val sshUrl = testService.sshUrl(GROUP, name)
        val marker = "marker-$name"
        val response = create(sshUrl, marker, DEVELOP, contentZip(), COMMIT_MESSAGE)
        assertCreateResult(response, 201, true, expectedState(marker, DEVELOP, true))
        val state = awaitState(sshUrl) { it.hasCommits }
        Assertions.assertEquals(expectedState(marker, DEVELOP, true), state)
        withClone(name) { git ->
            Assertions.assertEquals("refs/heads/$DEVELOP", git.repository.fullBranch)
            Assertions.assertEquals(listOf("refs/remotes/origin/$DEVELOP"), remoteBranches(git))
            val commit = git.log().call().single()
            Assertions.assertEquals(0, commit.parentCount)
            listOf(commit.authorIdent, commit.committerIdent).forEach {
                Assertions.assertEquals(AUTHOR_NAME, it.name)
                Assertions.assertEquals(AUTHOR_EMAIL, it.emailAddress)
            }
            Assertions.assertEquals("$COMMIT_MESSAGE\n\nProvisioning-Marker: $marker", commit.fullMessage.trimEnd())
            assertEntry(git.repository, commit, "run.sh", FileMode.EXECUTABLE_FILE, "content of run.sh")
            assertEntry(git.repository, commit, "src/a.txt", FileMode.REGULAR_FILE, "content of src/a.txt")
            assertEntry(git.repository, commit, "link", FileMode.SYMLINK, "src/a.txt")
        }
    }

    @Test
    fun createWithoutContentWithLongestMarkerTest() {
        val name = "create-empty-longest-marker"
        val sshUrl = testService.sshUrl(GROUP, name)
        val marker = "m-" + "x".repeat(253)
        Assertions.assertEquals(255, marker.length)
        assertCreateResult(create(sshUrl, marker, DEVELOP), 201, true, expectedState(marker, DEVELOP, false))
        val state = awaitState(sshUrl) { it.status == RepositoryStatus.PRESENT }
        Assertions.assertEquals(marker, state.marker)
        Assertions.assertFalse(state.hasCommits)
        Assertions.assertEquals(DEVELOP, defaultBranchOf(GROUP, name))
    }

    @Test
    fun createThroughClientTest() {
        val name = "create-through-client"
        val sshUrl = testService.sshUrl(GROUP, name)
        val marker = "marker-$name"
        val first = provisioningClient.createRepository(sshUrl, marker, DEVELOP, COMMIT_MESSAGE, contentZip())
        Assertions.assertTrue(first.created)
        Assertions.assertEquals(expectedState(marker, DEVELOP, true), first.state)
        val second = provisioningClient.createRepository(sshUrl, marker, DEVELOP, COMMIT_MESSAGE, contentZip())
        Assertions.assertFalse(second.created)
        Assertions.assertEquals(first.state, second.state)
    }

    @Test
    fun createRepeatedAfterSuccessTest() {
        val name = "create-repeated"
        val sshUrl = testService.sshUrl(GROUP, name)
        val marker = "marker-$name"
        assertCreateResult(create(sshUrl, marker, DEVELOP, contentZip()), 201, true, expectedState(marker, DEVELOP, true))
        val stateBefore = awaitState(sshUrl) { it.hasCommits && it.rootCommitMarker == marker }
        val headBefore = withClone(name) { headOf(it) }
        assertCreateResult(create(sshUrl, marker, DEVELOP, contentZip()), 200, false, stateBefore)
        Assertions.assertEquals(stateBefore, provisioningClient.getRepositoryState(sshUrl))
        Assertions.assertEquals(headBefore, withClone(name) { headOf(it) })
    }

    @Test
    fun createAfterLostResponseTest() {
        // The first call made the repository but its answer was lost; the caller sends the same marker and branch again, now with content.
        val name = "create-lost-response"
        val sshUrl = testService.sshUrl(GROUP, name)
        val marker = "marker-$name"
        assertCreateResult(create(sshUrl, marker, DEVELOP), 201, true, expectedState(marker, DEVELOP, false))
        assertCreateResult(create(sshUrl, marker, DEVELOP, contentZip()), 201, true, expectedState(marker, DEVELOP, true))
        awaitState(sshUrl) { it.hasCommits && it.rootCommitMarker == marker }
        withClone(name) { git ->
            val commit = git.log().call().single()
            assertEntry(git.repository, commit, "run.sh", FileMode.EXECUTABLE_FILE, "content of run.sh")
        }
    }

    @Test
    fun createForeignRepositoryTest() {
        val name = "create-foreign"
        val sshUrl = testService.sshUrl(GROUP, name)
        val otherMarker = "marker-other"
        assertCreateResult(create(sshUrl, otherMarker, DEVELOP), 201, true, expectedState(otherMarker, DEVELOP, false))
        val response = create(sshUrl, "marker-$name", DEVELOP, contentZip())
        assertRejected(response, 409, "REPOSITORY_EXISTS")
        Assertions.assertEquals(otherMarker, errorState(response).marker)
        val exists = Assertions.assertThrows(RepositoryExistsException::class.java) {
            provisioningClient.createRepository(sshUrl, "marker-$name", DEVELOP, null, contentZip())
        }
        Assertions.assertEquals(otherMarker, exists.state?.marker)
        val state = provisioningClient.getRepositoryState(sshUrl)
        Assertions.assertEquals(otherMarker, state.marker)
        Assertions.assertFalse(state.hasCommits)
    }

    @Test
    fun createOverForeignContentTest() {
        val name = "create-foreign-content"
        val sshUrl = testService.sshUrl(GROUP, name)
        val marker = "marker-$name"
        assertCreateResult(create(sshUrl, marker, DEVELOP), 201, true, expectedState(marker, DEVELOP, false))
        val foreignHead = pushForeignCommit(name)
        awaitState(sshUrl) { it.hasCommits }
        val response = create(sshUrl, marker, DEVELOP, contentZip())
        assertRejected(response, 409, "REPOSITORY_CONFLICT")
        Assertions.assertEquals(marker, errorState(response).marker)
        Assertions.assertTrue(errorState(response).hasCommits)
        val conflict = Assertions.assertThrows(RepositoryConflictException::class.java) {
            provisioningClient.createRepository(sshUrl, marker, DEVELOP, null, contentZip())
        }
        Assertions.assertEquals(marker, conflict.state?.marker)
        Assertions.assertEquals(foreignHead, withClone(name) { headOf(it) })
    }

    private fun create(
        sshUrl: String,
        marker: String,
        branch: String,
        content: ByteArray? = null,
        commitMessage: String? = null,
    ): HttpResponse<String> =
        httpCreate(
            sshUrl,
            ProvisioningTestAuth.withPermission(),
            listOfNotNull("marker" to marker, "branch" to branch, commitMessage?.let { "commitMessage" to it }).toMap(),
            content,
        )

    /** `run.sh` (executable), `src/a.txt` (regular) and the symlink `link` to `src/a.txt`. */
    private fun contentZip() =
        zipOfContents(
            Triple("run.sh", EXECUTABLE, "content of run.sh"),
            Triple("src/a.txt", REGULAR, "content of src/a.txt"),
            Triple("link", SYMLINK, "src/a.txt"),
        )

    /** The state a create answers with: built from the request, the root commit carrying the marker when there is content. */
    private fun expectedState(
        marker: String,
        branch: String,
        withContent: Boolean,
    ) = RepositoryState(RepositoryStatus.PRESENT, marker, branch, withContent, marker.takeIf { withContent })

    private fun assertCreateResult(
        response: HttpResponse<String>,
        status: Int,
        created: Boolean,
        state: RepositoryState,
    ) {
        Assertions.assertEquals(status, response.statusCode(), response.body())
        Assertions.assertEquals(
            CreateRepositoryResult(created, state),
            OBJECT_MAPPER.readValue(response.body(), CreateRepositoryResult::class.java),
        )
    }

    /** The `repositoryState` of a 409 body. */
    private fun errorState(response: HttpResponse<String>): RepositoryState =
        OBJECT_MAPPER.treeToValue(OBJECT_MAPPER.readTree(response.body()).path("repositoryState"), RepositoryState::class.java)

    /** Polls the state until it holds: Gitea keeps reporting an empty repository for a moment after a push. */
    private fun awaitState(
        sshUrl: String,
        predicate: (RepositoryState) -> Boolean,
    ): RepositoryState {
        var state = provisioningClient.getRepositoryState(sshUrl)
        repeat(STATE_POLLS) {
            if (predicate(state)) return state
            Thread.sleep(STATE_POLL_MILLIS)
            state = provisioningClient.getRepositoryState(sshUrl)
        }
        if (predicate(state)) return state
        throw AssertionError("The repository state of $sshUrl did not settle, the last one: $state")
    }

    /** Clones the repository into a temporary directory, runs [action] on it and deletes the directory. */
    private fun <T> withClone(
        repository: String,
        action: (Git) -> T,
    ): T {
        val directory = Files.createTempDirectory("ft-clone-$repository-").toFile()
        try {
            Git
                .cloneRepository()
                .setURI(vcsCloneUrl(GROUP, repository))
                .setDirectory(directory)
                .setCredentialsProvider(UsernamePasswordCredentialsProvider(vcsUser, vcsPassword))
                .call()
                .use { return action(it) }
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun headOf(git: Git): String = git.repository.resolve("HEAD").name

    private fun remoteBranches(git: Git): List<String> =
        git.repository.refDatabase
            .getRefsByPrefix("refs/remotes/origin/")
            .map { it.name }
            .filter { it != "refs/remotes/origin/HEAD" }

    private fun assertEntry(
        repository: Repository,
        commit: RevCommit,
        path: String,
        mode: FileMode,
        content: String,
    ) {
        TreeWalk.forPath(repository, path, commit.tree).use { walk ->
            Assertions.assertNotNull(walk, "$path is missing")
            Assertions.assertEquals(mode.bits, walk.getFileMode(0).bits, "mode of $path")
            Assertions.assertEquals(content, String(repository.open(walk.getObjectId(0)).bytes), "content of $path")
        }
    }

    /** Pushes a commit without a marker to `develop` of the repository, as someone else would; returns its id. */
    private fun pushForeignCommit(repository: String): String {
        val directory = Files.createTempDirectory("ft-foreign-$repository-").toFile()
        try {
            Git
                .init()
                .setDirectory(directory)
                .setInitialBranch(DEVELOP)
                .call()
                .use { git ->
                    File(directory, "foreign.txt").writeText("foreign content")
                    git.add().addFilepattern("foreign.txt").call()
                    val author = PersonIdent("Someone Else", "someone@example.org")
                    val commit = git
                        .commit()
                        .setMessage("Foreign commit")
                        .setAuthor(author)
                        .setCommitter(author)
                        .setSign(false)
                        .call()
                    git
                        .push()
                        .setRemote(vcsCloneUrl(GROUP, repository))
                        .setRefSpecs(RefSpec("refs/heads/$DEVELOP:refs/heads/$DEVELOP"))
                        .setCredentialsProvider(UsernamePasswordCredentialsProvider(vcsUser, vcsPassword))
                        .call()
                    return commit.name
                }
        } finally {
            directory.deleteRecursively()
        }
    }
    // </editor-fold>

    companion object {
        // Both must be in, and the second out of, `vcs-facade.vcs.services[].provisioning.allowed-groups` of the ft config.
        const val ABSENT_GROUP = "absentgroup"
        const val FORBIDDEN_GROUP = "forbidden"

        private const val BOUNDARY = "ft-boundary"
        private const val REGULAR = 0x81A4 // 0100644
        private const val EXECUTABLE = 0x81ED // 0100755
        private const val SYMLINK = 0xA1FF // 0120777

        private const val DEVELOP = "develop"
        private const val COMMIT_MESSAGE = "Initial import"

        // `vcs-facade.provisioning.commit-author` in ft/docker/application-vcs-facade.yml.
        private const val AUTHOR_NAME = "VCS Facade Provisioning"
        private const val AUTHOR_EMAIL = "vcs-facade-provisioning@example.org"

        // Up to about 5 seconds for the state to settle.
        private const val STATE_POLLS = 20
        private const val STATE_POLL_MILLIS = 250L

        private val OBJECT_MAPPER = jacksonObjectMapper()

        // Over the 1MB limit, and under what the server swallows of an unread body, so the 413 is answered, not a reset.
        private const val TOO_LARGE_BYTES = 1024 * 1024 + 256 * 1024

        private val PROVISIONING_PATHS = listOf("/rest/api/2/groups", "/rest/api/2/repository/state")

        val vcsFacadeHost = System.getProperty("test.vcs-facade-host")
            ?: throw Exception("System property 'test.vcs-facade-host' must be defined")

        @JvmStatic
        protected val client = ClassicVcsFacadeClient(object : VcsFacadeClientParametersProvider {
            override fun getApiUrl() = "http://$vcsFacadeHost"

            override fun getTimeRetryInMillis() = 180000
        })

        // Declared after `vcsFacadeHost`: the client reads its URL when it is built.
        @JvmStatic
        protected val provisioningClient = ClassicVcsFacadeClient(object : VcsFacadeClientParametersProvider {
            override fun getApiUrl() = "http://$vcsFacadeHost"

            override fun getTimeRetryInMillis() = 180000

            override fun getBearerToken() = ProvisioningTestAuth.withPermission()
        })

        val vcsFacadeExternalHost = System.getProperty("test.vcs-facade-external-host")
            ?: throw Exception("System property 'test.vcs-facade-external-host' must be defined")

        val vcsHost: String = System.getProperty("test.vcs-host")
            ?: throw Exception("System property 'test.vcs-host' must be defined")

        val vcsExternalHost = System.getProperty("test.vcs-external-host")
            ?: throw Exception("System property 'test.vcs-external-host' must be defined")
    }
}
