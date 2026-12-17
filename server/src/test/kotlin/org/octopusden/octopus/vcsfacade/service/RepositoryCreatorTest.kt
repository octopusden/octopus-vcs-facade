package org.octopusden.octopus.vcsfacade.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.octopusden.octopus.vcsfacade.client.common.dto.CreateRepositoryResult
import org.octopusden.octopus.vcsfacade.client.common.dto.RepositoryState
import org.octopusden.octopus.vcsfacade.client.common.dto.RepositoryStatus
import org.octopusden.octopus.vcsfacade.client.common.exception.InvalidRequestException
import org.octopusden.octopus.vcsfacade.client.common.exception.NotFoundException
import org.octopusden.octopus.vcsfacade.client.common.exception.RepositoryConflictException
import org.octopusden.octopus.vcsfacade.client.common.exception.RepositoryEmptyException
import org.octopusden.octopus.vcsfacade.client.common.exception.RepositoryExistsException

class RepositoryCreatorTest {
    private val missing = RepositoryState(RepositoryStatus.MISSING)

    private val content = ContentValidator(1024 * 1024).validate(TestZips.zip { file("a.txt").executable("run.sh") })

    private val pusher = RecordingPusher()
    private val pauses = mutableListOf<Long>()
    private val creator = RepositoryCreator(pusher) { pauses += it }

    private fun empty(
        marker: String? = "m1",
        branch: String? = "main",
    ) = RepositoryState(RepositoryStatus.PRESENT, marker, branch, hasCommits = false)

    private fun withCommits(
        marker: String? = "m1",
        root: String? = "m1",
        branch: String? = "main",
    ) = RepositoryState(RepositoryStatus.PRESENT, marker, branch, hasCommits = true, rootCommitMarker = root)

    /**
     * Answers the scripted [reads] in order (the last one repeats) and records every call. A create or a push
     * does not change what it shows: a test scripts that through the reads.
     */
    private class FakeProvider(
        vararg reads: RepositoryState,
    ) : ProvisioningProvider {
        private val script = reads.toList()
        var reads = 0
        val rootMarkersAsked = mutableListOf<String?>()
        val creates = mutableListOf<Pair<String, String>>()
        var createFailure: RuntimeException? = null
        var pushTargetFailure: RuntimeException? = null
        var groupExists = true
        var groupFailure: RuntimeException? = null
        var groupChecks = 0

        /** Read number [n] (from 1) throws instead of answering. */
        var failReadNumber: Int? = null
        var readFailure: RuntimeException? = null

        override fun getRepositoryState(
            group: String,
            repository: String,
            rootMarkerFor: String?,
        ): RepositoryState {
            rootMarkersAsked += rootMarkerFor
            reads++
            if (reads == failReadNumber) throw readFailure!!
            return script[minOf(reads, script.size) - 1]
        }

        override fun createRepository(
            group: String,
            repository: String,
            description: String,
            defaultBranch: String,
        ) {
            creates += description to defaultBranch
            createFailure?.let { throw it }
        }

        override fun groupExists(group: String): Boolean {
            groupChecks++
            groupFailure?.let { throw it }
            return groupExists
        }

        override fun pushTarget(
            group: String,
            repository: String,
        ): PushTarget {
            pushTargetFailure?.let { throw it }
            return PushTarget("https://git.example.org/g/r.git", PushAuth.Bearer("t"))
        }
    }

    private fun request(
        marker: String = "m1",
        branch: String = "main",
        commitMessage: String? = null,
        withContent: Boolean = true,
    ) = CreateRequest(marker, branch, commitMessage, content.takeIf { withContent })

    private fun create(
        provider: FakeProvider,
        request: CreateRequest = request(),
    ): CreateRepositoryResult = creator.create(provider, "g", "r", request)

    private fun assertNothingWritten(provider: FakeProvider) {
        assertTrue(provider.creates.isEmpty())
        assertTrue(pusher.pushes.isEmpty())
    }

    // the table of design D4

    @Test
    fun `missing without content creates with the marker and the branch and answers 201`() {
        val provider = FakeProvider(missing)
        val result = create(provider, request(withContent = false))
        assertEquals(listOf("m1" to "main"), provider.creates)
        assertTrue(pusher.pushes.isEmpty())
        assertTrue(result.created)
        assertEquals(empty(), result.state)
    }

    @Test
    fun `missing with content creates then pushes one commit and answers 201`() {
        val provider = FakeProvider(missing)
        val result = create(provider, request(branch = "develop"))
        assertEquals(listOf("m1" to "develop"), provider.creates)
        assertEquals(1, pusher.pushes.size)
        assertSame(content, pusher.commits.single().content)
        assertTrue(result.created)
        assertEquals(RepositoryState(RepositoryStatus.PRESENT, "m1", "develop", true, "m1"), result.state)
    }

    @Test
    fun `ours and empty with content pushes without creating and answers 201`() {
        val provider = FakeProvider(empty())
        val result = create(provider)
        assertTrue(provider.creates.isEmpty())
        assertEquals(1, pusher.pushes.size)
        assertTrue(result.created)
        assertEquals(RepositoryState(RepositoryStatus.PRESENT, "m1", "main", true, "m1"), result.state)
    }

    @Test
    fun `ours and empty without content writes nothing and answers 200 with the state as read`() {
        val provider = FakeProvider(empty())
        val result = create(provider, request(withContent = false))
        assertNothingWritten(provider)
        assertFalse(result.created)
        assertEquals(empty(), result.state)
    }

    @Test
    fun `ours with commits and our root trailer answers 200 and writes nothing`() {
        val provider = FakeProvider(withCommits(root = "m1"))
        val result = create(provider)
        assertNothingWritten(provider)
        assertFalse(result.created)
        assertEquals(withCommits(root = "m1"), result.state)
    }

    @Test
    fun `ours with commits and another root trailer with content is a conflict carrying the state`() {
        val state = withCommits(root = "someone else")
        val provider = FakeProvider(state)
        val exception = assertThrows(RepositoryConflictException::class.java) { create(provider) }
        assertEquals(state, exception.state)
        assertNothingWritten(provider)
    }

    @Test
    fun `ours with commits and no root trailer with content is a conflict`() {
        val provider = FakeProvider(withCommits(root = null))
        assertThrows(RepositoryConflictException::class.java) { create(provider) }
        assertNothingWritten(provider)
    }

    @Test
    fun `ours with commits and no content answers 200 whatever the root trailer`() {
        val provider = FakeProvider(withCommits(root = "someone else"))
        val result = create(provider, request(withContent = false))
        assertNothingWritten(provider)
        assertFalse(result.created)
        assertEquals(withCommits(root = "someone else"), result.state)
    }

    @Test
    fun `another description is exists, with or without content, carrying the state`() {
        listOf(true, false).forEach { withContent ->
            val state = withCommits(marker = "other", root = "other")
            val provider = FakeProvider(state)
            val exception = assertThrows(RepositoryExistsException::class.java) {
                create(provider, request(withContent = withContent))
            }
            assertEquals(state, exception.state)
            assertNothingWritten(provider)
        }
    }

    // ownership the service cannot settle: a cleared description and copied history look the same

    @Test
    fun `a cleared description with our root trailer is exists, with or without content, and writes nothing`() {
        listOf(true, false).forEach { withContent ->
            val state = withCommits(marker = null, root = "m1")
            val provider = FakeProvider(state)
            val exception = assertThrows(RepositoryExistsException::class.java) {
                create(provider, request(withContent = withContent))
            }
            assertEquals(state, exception.state)
            assertNothingWritten(provider)
        }
    }

    @Test
    fun `copied history under another description is exists, with or without content, and writes nothing`() {
        listOf(true, false).forEach { withContent ->
            val state = withCommits(marker = "other", root = "m1")
            val provider = FakeProvider(state)
            val exception = assertThrows(RepositoryExistsException::class.java) {
                create(provider, request(withContent = withContent))
            }
            assertEquals(state, exception.state)
            assertNothingWritten(provider)
        }
    }

    // Bitbucket: the default branch has no commits while another branch has; the root and the default branch are unknown

    @Test
    fun `ours with commits and an unknown root and default branch with content is a conflict carrying the state`() {
        val state = withCommits(root = null, branch = null)
        val provider = FakeProvider(state)
        val exception = assertThrows(RepositoryConflictException::class.java) { create(provider) }
        assertEquals(state, exception.state)
        assertNothingWritten(provider)
    }

    @Test
    fun `ours with commits and an unknown root and default branch without content answers 200`() {
        val state = withCommits(root = null, branch = null)
        val provider = FakeProvider(state)
        val result = create(provider, request(withContent = false))
        assertNothingWritten(provider)
        assertFalse(result.created)
        assertEquals(state, result.state)
    }

    @Test
    fun `the first state read asks for the root only against the request's marker`() {
        val provider = FakeProvider(withCommits(marker = "other", root = null))
        assertThrows(RepositoryExistsException::class.java) { create(provider, request(marker = "m1")) }
        assertEquals(listOf<String?>("m1"), provider.rootMarkersAsked)
    }

    @Test
    fun `no description is not ours`() {
        val provider = FakeProvider(empty(marker = null))
        assertThrows(RepositoryExistsException::class.java) { create(provider) }
        assertNothingWritten(provider)
    }

    @Test
    fun `the marker is compared exactly`() {
        val provider = FakeProvider(empty(marker = "M1"))
        assertThrows(RepositoryExistsException::class.java) { create(provider, request(marker = "m1")) }
    }

    @Test
    fun `the trailer is compared to the marker exactly`() {
        val provider = FakeProvider(withCommits(marker = "m1", root = "m1 "))
        assertThrows(RepositoryConflictException::class.java) { create(provider) }
    }

    @Test
    fun `a foreign marker never reaches the create or the push`() {
        val provider = FakeProvider(empty(marker = "other"))
        assertThrows(RepositoryExistsException::class.java) { create(provider) }
        assertNothingWritten(provider)
    }

    // the default branch of an empty repository

    @Test
    fun `ours and empty on another default branch is a conflict with or without content and writes nothing`() {
        listOf(true, false).forEach { withContent ->
            val state = empty(branch = "master")
            val provider = FakeProvider(state)
            val exception = assertThrows(RepositoryConflictException::class.java) {
                create(provider, request(branch = "main", withContent = withContent))
            }
            assertEquals(state, exception.state)
            assertNothingWritten(provider)
        }
    }

    @Test
    fun `ours and empty with an unknown default branch is pushed and answers 201`() {
        val provider = FakeProvider(empty(branch = null))
        val result = create(provider, request(branch = "develop"))
        assertEquals("develop", pusher.commits.single().branch)
        assertTrue(result.created)
        assertEquals("develop", result.state.defaultBranch)
    }

    @Test
    fun `ours and empty with an unknown default branch and no content answers 200`() {
        val provider = FakeProvider(empty(branch = null))
        val result = create(provider, request(withContent = false))
        assertNothingWritten(provider)
        assertFalse(result.created)
        assertNull(result.state.defaultBranch)
    }

    // what the commit carries

    @Test
    fun `the commit has the requested branch and a message ending with the marker trailer`() {
        create(FakeProvider(missing), request(branch = "develop"))
        assertEquals("develop", pusher.commits.single().branch)
        assertEquals("Initial content\n\nProvisioning-Marker: m1", pusher.commits.single().message)
        pusher.pushes.clear()
        create(FakeProvider(missing), request(commitMessage = "Seed the component"))
        assertEquals("Seed the component\n\nProvisioning-Marker: m1", pusher.commits.single().message)
    }

    @Test
    fun `the push goes where the provider says`() {
        create(FakeProvider(missing))
        assertEquals(PushTarget("https://git.example.org/g/r.git", PushAuth.Bearer("t")), pusher.pushes.single().first)
    }

    // 201 is built from the request

    @Test
    fun `the 201 after a push is built from the request without a read after the write`() {
        val provider = FakeProvider(missing)
        val result = create(provider, request(branch = "develop"))
        assertEquals(RepositoryState(RepositoryStatus.PRESENT, "m1", "develop", true, "m1"), result.state)
        assertEquals(1, provider.reads, "only the read that decided")
    }

    @Test
    fun `the 201 after a create without content is built from the request without a read after the write`() {
        val provider = FakeProvider(missing)
        val result = create(provider, request(branch = "develop", withContent = false))
        assertEquals(RepositoryState(RepositoryStatus.PRESENT, "m1", "develop", false, null), result.state)
        assertEquals(1, provider.reads, "only the read that decided")
    }

    // create races

    @Test
    fun `a create that fails while the repository now exists as ours and empty is settled by a push`() {
        val provider = FakeProvider(missing, empty())
        provider.createFailure = IllegalStateException("repository already exists")
        val result = create(provider)
        assertEquals(1, provider.creates.size)
        assertEquals(1, pusher.pushes.size)
        assertTrue(result.created)
        assertEquals(2, provider.reads)
    }

    @Test
    fun `the read after a failed create asks for the root only against the request's marker`() {
        val provider = FakeProvider(missing, withCommits(marker = "other", root = null))
        provider.createFailure = IllegalStateException("repository already exists")
        assertThrows(RepositoryExistsException::class.java) { create(provider, request(marker = "m1")) }
        assertEquals(listOf<String?>("m1", "m1"), provider.rootMarkersAsked)
    }

    @Test
    fun `a lost create race against a foreign repository is exists`() {
        val provider = FakeProvider(missing, withCommits(marker = "other", root = "other"))
        provider.createFailure = IllegalStateException("repository already exists")
        val exception = assertThrows(RepositoryExistsException::class.java) { create(provider) }
        assertEquals("other", exception.state?.marker)
        assertTrue(pusher.pushes.isEmpty())
    }

    @Test
    fun `a lost create race against our finished repository is 200`() {
        val provider = FakeProvider(missing, withCommits())
        provider.createFailure = IllegalStateException("repository already exists")
        val result = create(provider)
        assertFalse(result.created)
        assertTrue(pusher.pushes.isEmpty())
    }

    @Test
    fun `a create that fails while the repository is still missing and the group is there is a failure with the original as cause`() {
        val provider = FakeProvider(missing)
        val failure = IllegalStateException("provider down")
        provider.createFailure = failure
        val thrown = assertThrows(IllegalStateException::class.java) { create(provider) }
        assertEquals("The repository could not be created", thrown.message)
        assertSame(failure, thrown.cause)
        assertEquals(1, provider.creates.size, "the create is tried once, not in a loop")
        assertEquals(2, provider.reads, "one read before, one after the failed create")
        assertEquals(1, provider.groupChecks)
        assertTrue(pusher.pushes.isEmpty())
    }

    @Test
    fun `a provider not found of the create never escapes when the group is there`() {
        val provider = FakeProvider(missing)
        val failure = NotFoundException("repository not found")
        provider.createFailure = failure
        val thrown = assertThrows(IllegalStateException::class.java) { create(provider) }
        assertSame(failure, thrown.cause)
    }

    @Test
    fun `a create that fails while the group is missing is an invalid request and never a not found`() {
        val provider = FakeProvider(missing)
        provider.createFailure = NotFoundException("project not found")
        provider.groupExists = false
        val thrown = assertThrows(InvalidRequestException::class.java) { create(provider) }
        assertEquals("The project or organisation of the repository does not exist", thrown.message)
        assertTrue(pusher.pushes.isEmpty())
    }

    @Test
    fun `a create that fails and a group check that fails is a failure with the original as cause and the check suppressed`() {
        val provider = FakeProvider(missing)
        val failure = NotFoundException("project not found")
        val groupFailure = IllegalStateException("group check down")
        provider.createFailure = failure
        provider.groupFailure = groupFailure
        val thrown = assertThrows(IllegalStateException::class.java) { create(provider) }
        assertSame(failure, thrown.cause)
        assertEquals(listOf<Throwable>(groupFailure), failure.suppressed.toList())
    }

    @Test
    fun `a create that fails and a re-read that fails is a failure with the original as cause and the read failure suppressed`() {
        val provider = FakeProvider(missing)
        val failure = NotFoundException("project not found")
        val readFailure = IllegalStateException("read down")
        provider.createFailure = failure
        provider.failReadNumber = 2
        provider.readFailure = readFailure
        val thrown = assertThrows(IllegalStateException::class.java) { create(provider) }
        assertSame(failure, thrown.cause)
        assertEquals(listOf<Throwable>(readFailure), thrown.suppressed.toList())
        assertTrue(pusher.pushes.isEmpty())
    }

    // a rejected push

    @Test
    fun `a push rejected because the branch exists answers 200 when our trailer is on the root`() {
        val provider = FakeProvider(empty(), withCommits(root = "m1"))
        pusher.failure = PushRejectedException("branch exists")
        val result = create(provider)
        assertFalse(result.created)
        assertEquals(withCommits(root = "m1"), result.state)
        assertTrue(pauses.isEmpty())
    }

    @Test
    fun `a push rejected because the branch exists is a conflict when the root is not ours`() {
        val provider = FakeProvider(empty(), withCommits(root = "someone else"))
        pusher.failure = PushRejectedException("branch exists")
        val exception = assertThrows(RepositoryConflictException::class.java) { create(provider) }
        assertEquals(withCommits(root = "someone else"), exception.state)
    }

    @Test
    fun `a push rejected while the provider still shows the repository empty is read again until it catches up`() {
        val provider = FakeProvider(empty(), empty(), empty(), withCommits(root = "m1"))
        pusher.failure = PushRejectedException("branch exists")
        val result = create(provider)
        assertFalse(result.created)
        assertEquals(withCommits(root = "m1"), result.state)
        assertEquals(4, provider.reads, "one read to decide, then until the commits show")
        assertEquals(listOf(500L, 500L), pauses)
    }

    @Test
    fun `every read after a rejected push asks for the root only against the request's marker`() {
        val provider = FakeProvider(empty(), empty(), empty(), withCommits(root = "m1"))
        pusher.failure = PushRejectedException("branch exists")
        create(provider, request(marker = "m1"))
        assertEquals(List(4) { "m1" }, provider.rootMarkersAsked, "the deciding read and the three after the push")
    }

    @Test
    fun `a rejected push against a repository that stays empty is read 6 times with 5 pauses then REPOSITORY_EMPTY`() {
        val provider = FakeProvider(empty())
        val rejected = PushRejectedException("hook declined")
        pusher.failure = rejected
        val exception = assertThrows(RepositoryEmptyException::class.java) { create(provider) }
        assertEquals(1 + RepositoryCreator.MAX_STATE_READS, provider.reads, "the deciding read and then 6")
        assertEquals(List(5) { 500L }, pauses)
        assertSame(rejected, exception.cause)
    }

    @Test
    fun `a rejected push against a repository that shows commits without our trailer is a conflict`() {
        val provider = FakeProvider(empty(), withCommits(root = null))
        pusher.failure = PushRejectedException("branch exists")
        val exception = assertThrows(RepositoryConflictException::class.java) { create(provider) }
        assertEquals(withCommits(root = null), exception.state)
    }

    @Test
    fun `a rejected push against a repository that vanished is a conflict with the missing state`() {
        val provider = FakeProvider(empty(), missing)
        pusher.failure = PushRejectedException("branch exists")
        val exception = assertThrows(RepositoryConflictException::class.java) { create(provider) }
        assertEquals(missing, exception.state)
        assertEquals("The push was rejected and the repository is no longer there", exception.message)
        assertTrue(pauses.isEmpty())
    }

    @Test
    fun `a rejected push against a repository now described by someone else is exists carrying the state`() {
        val state = withCommits(marker = "other", root = "other")
        val provider = FakeProvider(empty(), state)
        pusher.failure = PushRejectedException("branch exists")
        val exception = assertThrows(RepositoryExistsException::class.java) { create(provider) }
        assertEquals(state, exception.state)
        assertEquals("The repository exists and does not carry the request's marker", exception.message)
    }

    @Test
    fun `a rejected push against an empty repository now described by someone else is exists without further reads`() {
        val state = empty(marker = "other")
        val provider = FakeProvider(empty(), state)
        pusher.failure = PushRejectedException("branch exists")
        val exception = assertThrows(RepositoryExistsException::class.java) { create(provider) }
        assertEquals(state, exception.state)
    }

    @Test
    fun `a rejected push writes nothing more in any case`() {
        listOf(withCommits(root = "m1"), withCommits(root = null), missing, withCommits(marker = "o", root = "o")).forEach {
            val provider = FakeProvider(empty(), it)
            pusher.failure = PushRejectedException("branch exists")
            pusher.pushes.clear()
            runCatching { create(provider) }
            assertTrue(provider.creates.isEmpty())
            assertEquals(1, pusher.pushes.size)
        }
    }

    // a push that failed otherwise than by rejection

    @Test
    fun `a push that fails after the create is REPOSITORY_EMPTY after the reads with no further writes`() {
        val provider = FakeProvider(missing, empty())
        val failure = PushFailedException("connection reset")
        pusher.failure = failure
        val exception = assertThrows(RepositoryEmptyException::class.java) { create(provider) }
        assertSame(failure, exception.cause)
        assertEquals(1, provider.creates.size)
        assertEquals(1, pusher.pushes.size)
        assertEquals(1 + RepositoryCreator.MAX_STATE_READS, provider.reads, "the deciding read and then 6")
        assertEquals(List(5) { 500L }, pauses)
    }

    @Test
    fun `a push that fails on a repository found ours and empty is REPOSITORY_EMPTY too`() {
        val provider = FakeProvider(empty())
        val failure = PushFailedException("connection reset")
        pusher.failure = failure
        val exception = assertThrows(RepositoryEmptyException::class.java) { create(provider) }
        assertSame(failure, exception.cause)
        assertTrue(provider.creates.isEmpty())
    }

    @Test
    fun `an unexpected failure of the push is REPOSITORY_EMPTY too`() {
        val provider = FakeProvider(missing, empty())
        val failure = IllegalStateException("surprise")
        pusher.failure = failure
        val exception = assertThrows(RepositoryEmptyException::class.java) { create(provider) }
        assertSame(failure, exception.cause)
    }

    @Test
    fun `a push that fails but whose commit the state shows is 200 and not created`() {
        val provider = FakeProvider(missing, withCommits(root = "m1"))
        pusher.failure = PushFailedException("acknowledgement lost")
        val result = create(provider)
        assertFalse(result.created)
        assertEquals(withCommits(root = "m1"), result.state)
        assertEquals(1, provider.creates.size)
        assertEquals(1, pusher.pushes.size)
        assertTrue(pauses.isEmpty())
    }

    @Test
    fun `a push that fails and whose commit shows only after a re-read is 200`() {
        val provider = FakeProvider(empty(), empty(), withCommits(root = "m1"))
        pusher.failure = PushFailedException("acknowledgement lost")
        val result = create(provider)
        assertFalse(result.created)
        assertEquals(listOf(500L), pauses)
    }

    @Test
    fun `a push that fails and reads that fail is a failure with the push failure as cause and the read failure suppressed`() {
        val provider = FakeProvider(missing)
        val failure = PushFailedException("connection reset")
        val readFailure = IllegalStateException("read down")
        pusher.failure = failure
        provider.failReadNumber = 2
        provider.readFailure = readFailure
        val exception = assertThrows(IllegalStateException::class.java) { create(provider) }
        assertEquals("The push failed and the state of the repository could not be read", exception.message)
        assertSame(failure, exception.cause)
        assertEquals(listOf<Throwable>(readFailure), exception.suppressed.toList())
    }

    @Test
    fun `a rejected push and reads that fail is a failure with the rejection as cause and the read failure suppressed`() {
        val provider = FakeProvider(empty())
        val rejected = PushRejectedException("hook declined")
        val readFailure = NotFoundException("repository not found")
        pusher.failure = rejected
        provider.failReadNumber = 2
        provider.readFailure = readFailure
        val exception = assertThrows(IllegalStateException::class.java) { create(provider) }
        assertEquals("The push was rejected and the state of the repository could not be read", exception.message)
        assertSame(rejected, exception.cause)
        assertEquals(listOf<Throwable>(readFailure), exception.suppressed.toList())
    }

    @Test
    fun `a push that fails against foreign content is a conflict with the failure suppressed`() {
        val provider = FakeProvider(empty(), withCommits(root = "someone else"))
        val failure = PushFailedException("connection reset")
        pusher.failure = failure
        val exception = assertThrows(RepositoryConflictException::class.java) { create(provider) }
        assertEquals(withCommits(root = "someone else"), exception.state)
        assertEquals(listOf<Throwable>(failure), exception.suppressed.toList())
    }

    @Test
    fun `a push that fails against a repository that vanished is a conflict`() {
        val provider = FakeProvider(empty(), missing)
        pusher.failure = PushFailedException("connection reset")
        val exception = assertThrows(RepositoryConflictException::class.java) { create(provider) }
        assertEquals(missing, exception.state)
        assertEquals("The push failed and the repository is no longer there", exception.message)
    }

    @Test
    fun `a push that fails against a repository now described by someone else is exists`() {
        val state = empty(marker = "other")
        val provider = FakeProvider(empty(), state)
        pusher.failure = PushFailedException("connection reset")
        val exception = assertThrows(RepositoryExistsException::class.java) { create(provider) }
        assertEquals(state, exception.state)
    }

    @Test
    fun `a push target that cannot be had after the create fails as it is and nothing is pushed`() {
        val provider = FakeProvider(missing)
        val failure = IllegalStateException("no clone url")
        provider.pushTargetFailure = failure
        val thrown = assertThrows(IllegalStateException::class.java) { create(provider) }
        assertSame(failure, thrown)
        assertEquals(1, provider.creates.size)
        assertTrue(pusher.pushes.isEmpty())
    }

    @Test
    fun `a provider not found while the push target is looked up is wrapped and never escapes`() {
        val provider = FakeProvider(empty())
        val failure = NotFoundException("repository not found")
        provider.pushTargetFailure = failure
        val thrown = assertThrows(IllegalStateException::class.java) { create(provider) }
        assertSame(failure, thrown.cause)
        assertTrue(pusher.pushes.isEmpty())
    }

    @Test
    fun `an exception message names neither the group, the repository nor the marker`() {
        val provider = FakeProvider(empty(marker = "secret-marker"))
        val exception = assertThrows(RepositoryExistsException::class.java) { create(provider) }
        listOf("g/r", "secret-marker").forEach { assertFalse(exception.message!!.contains(it)) }
    }
}
