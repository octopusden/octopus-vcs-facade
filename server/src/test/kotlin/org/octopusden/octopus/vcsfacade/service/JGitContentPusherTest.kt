package org.octopusden.octopus.vcsfacade.service

import com.sun.net.httpserver.HttpServer
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.treewalk.TreeWalk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The commit is built from the zip entries without a working tree; a local bare repository stands in for the
 * remote, so the transport is not under test here.
 */
class JGitContentPusherTest {
    @TempDir
    lateinit var tmp: Path

    private val pusher = JGitContentPusher("Provisioner", "provisioner@example.org")
    private val auth = PushAuth.Basic("u", "p")
    private val workDirectories = mutableListOf<Path>()

    private fun bareRemote(): Pair<Path, PushTarget> {
        val dir = tmp.resolve("remote.git")
        Git
            .init()
            .setBare(true)
            .setDirectory(dir.toFile())
            .call()
            .close()
        return dir to PushTarget(dir.toUri().toString(), auth)
    }

    private fun spec(
        message: String = "Initial content\n\nProvisioning-Marker: m1",
        branch: String = "develop",
        block: TestZips.() -> Unit,
    ) = CommitSpec(branch, message, ContentValidator(1024 * 1024).validate(TestZips.zip(block)))

    private fun entries(
        remote: Path,
        branch: String,
    ): Map<String, Pair<FileMode, String>> =
        Git.open(remote.toFile()).use { git ->
            val repository = git.repository
            val head = repository.resolve("refs/heads/$branch")!!
            RevWalk(repository).use { walk ->
                val tree = walk.parseCommit(head).tree
                TreeWalk(repository).use { treeWalk ->
                    treeWalk.addTree(tree)
                    treeWalk.isRecursive = true
                    buildMap {
                        while (treeWalk.next()) {
                            put(treeWalk.pathString, treeWalk.getFileMode(0) to String(repository.open(treeWalk.getObjectId(0)).bytes))
                        }
                    }
                }
            }
        }

    @Test
    fun `pushes the files with their modes, symlinks and nested directories as one commit`() {
        val (remote, target) = bareRemote()
        pusher.push(
            target,
            spec {
                file("README.md", "hello")
                executable("bin/run.sh")
                file("src/main/App.kt", "class App")
                symlink("latest", "README.md")
                directory("empty-dir")
            },
        )
        val files = entries(remote, "develop")
        assertEquals(setOf("README.md", "bin/run.sh", "src/main/App.kt", "latest"), files.keys)
        assertEquals(FileMode.REGULAR_FILE to "hello", files.getValue("README.md"))
        assertEquals(FileMode.EXECUTABLE_FILE, files.getValue("bin/run.sh").first)
        assertEquals(FileMode.REGULAR_FILE, files.getValue("src/main/App.kt").first)
        assertEquals(FileMode.SYMLINK to "README.md", files.getValue("latest"))
    }

    @Test
    fun `an identical second push is rejected as the branch exists and leaves the first commit`() {
        val (remote, target) = bareRemote()
        val fixed = JGitContentPusher("Provisioner", "provisioner@example.org", clock = { Instant.ofEpochSecond(1_700_000_000) })
        val commitSpec = spec { file("a.txt", "same") }
        fixed.push(target, commitSpec)
        val first = Git.open(remote.toFile()).use { it.repository.resolve("refs/heads/develop") }
        assertThrows(PushRejectedException::class.java) { fixed.push(target, commitSpec) }
        val after = Git.open(remote.toFile()).use { it.repository.resolve("refs/heads/develop") }
        assertEquals(first, after)
    }

    @Test
    fun `the commit has the message, the configured author and committer and no parent`() {
        val (remote, target) = bareRemote()
        pusher.push(target, spec(message = "Seed\n\nProvisioning-Marker: m1") { file("a.txt") })
        Git.open(remote.toFile()).use { git ->
            val commits = git
                .log()
                .add(git.repository.resolve("refs/heads/develop"))
                .call()
                .toList()
            assertEquals(1, commits.size)
            val commit = commits.single()
            assertEquals("Seed\n\nProvisioning-Marker: m1", commit.fullMessage)
            assertEquals(0, commit.parentCount)
            assertEquals("Provisioner", commit.authorIdent.name)
            assertEquals("provisioner@example.org", commit.authorIdent.emailAddress)
            assertEquals("Provisioner", commit.committerIdent.name)
            assertEquals("provisioner@example.org", commit.committerIdent.emailAddress)
        }
    }

    @Test
    fun `the trailer of the pushed commit reads back through the marker parser`() {
        val (remote, target) = bareRemote()
        val message = ProvisioningMarker.commitMessage("Seed the component", "marker-42")
        pusher.push(target, spec(message = message) { file("a.txt") })
        Git.open(remote.toFile()).use { git ->
            val commit = git
                .log()
                .add(git.repository.resolve("refs/heads/develop"))
                .call()
                .single()
            assertEquals("marker-42", ProvisioningMarker.parse(commit.fullMessage))
        }
    }

    @Test
    fun `only the target branch is created`() {
        val (remote, target) = bareRemote()
        pusher.push(target, spec(branch = "feature/x") { file("a.txt") })
        Git.open(remote.toFile()).use { git ->
            assertEquals(listOf("refs/heads/feature/x"), git.branchList().call().map { it.name })
        }
    }

    @Test
    fun `a push to a branch that exists is rejected and leaves it untouched`() {
        val (remote, target) = bareRemote()
        pusher.push(target, spec(message = "first\n\nProvisioning-Marker: m1") { file("a.txt", "one") })
        assertThrows(PushRejectedException::class.java) {
            pusher.push(target, spec(message = "second\n\nProvisioning-Marker: m2") { file("a.txt", "two") })
        }
        assertEquals("one", entries(remote, "develop").getValue("a.txt").second)
        Git.open(remote.toFile()).use { git ->
            assertEquals(
                1,
                git
                    .log()
                    .add(git.repository.resolve("refs/heads/develop"))
                    .call()
                    .count(),
            )
        }
    }

    @Test
    fun `a branch name that is not valid is refused before anything is pushed or created`() {
        val (remote, target) = bareRemote()
        listOf("../x", "a..b", "/x", "x.lock", "a b").forEach { branch ->
            assertThrows(IllegalArgumentException::class.java) { trackingPusher().push(target, spec(branch = branch) { file("a.txt") }) }
        }
        assertTrue(workDirectories.isEmpty(), "no work directory is created")
        Git.open(remote.toFile()).use { git -> assertTrue(git.branchList().call().isEmpty()) }
    }

    @Test
    fun `a push to a remote that cannot be reached fails`() {
        val missing = PushTarget(tmp.resolve("nowhere.git").toUri().toString(), auth)
        assertThrows(PushFailedException::class.java) { pusher.push(missing, spec { file("a.txt") }) }
    }

    @Test
    fun `a push to a port nothing listens on fails`() {
        val unreachable = PushTarget("http://127.0.0.1:1/g/r.git", auth)
        val exception = assertThrows(PushFailedException::class.java) { pusher.push(unreachable, spec { file("a.txt") }) }
        assertNotNull(exception.message)
    }

    // The commit is built in a temporary bare repository on disk, which is removed in every outcome.

    private fun trackingPusher() =
        JGitContentPusher("Provisioner", "provisioner@example.org") {
            Files
                .createTempDirectory(tmp, "work-")
                .also { workDirectories.add(it) }
        }

    private fun assertWorkDirectoryGone() {
        assertEquals(1, workDirectories.size, "the commit is built in a work directory")
        assertTrue(
            !Files
                .exists(workDirectories.single()),
            "${workDirectories.single()} is left behind",
        )
    }

    @Test
    fun `the work directory is gone after a successful push`() {
        val (_, target) = bareRemote()
        trackingPusher().push(target, spec { file("a.txt").executable("run.sh") })
        assertWorkDirectoryGone()
    }

    @Test
    fun `the work directory is gone after a rejected push`() {
        val (_, target) = bareRemote()
        pusher.push(target, spec { file("a.txt") })
        // a different message, so the commit is another one and the branch really is taken
        assertThrows(PushRejectedException::class.java) { trackingPusher().push(target, spec(message = "other") { file("a.txt") }) }
        assertWorkDirectoryGone()
    }

    @Test
    fun `the work directory is gone after a failed push`() {
        val unreachable = PushTarget(tmp.resolve("nowhere.git").toUri().toString(), auth)
        assertThrows(PushFailedException::class.java) { trackingPusher().push(unreachable, spec { file("a.txt") }) }
        assertWorkDirectoryGone()
    }

    @Test
    fun `the work directory is gone when building the commit fails`() {
        val (_, target) = bareRemote()
        // an entry the zip no longer holds: the blob cannot be written
        val lying = ValidatedZip(
            ZipSource.OfBytes(TestZips.zip { file("a.txt", "abc") }),
            listOf(ZipContentEntry("a.txt", ZipContentEntry.Type.REGULAR, 3)),
            mapOf("a.txt" to "missing.txt"),
        )
        assertThrows(PushFailedException::class.java) { trackingPusher().push(target, CommitSpec("develop", "m", lying)) }
        assertWorkDirectoryGone()
    }

    /** Serves "not git" to every request; [block] gets the clone URL and the Authorization headers seen so far. */
    private fun withNonGitServer(block: (String, List<String?>) -> Unit) {
        val seen = CopyOnWriteArrayList<String?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            seen.add(exchange.requestHeaders.getFirst("Authorization"))
            val body = "not git".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}/g/r.git", seen)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `a push over HTTP to a server that does not speak git fails`() {
        withNonGitServer { url, _ ->
            assertThrows(PushFailedException::class.java) { pusher.push(PushTarget(url, auth), spec { file("a.txt") }) }
        }
    }

    @Test
    fun `a token is sent as a bearer header over HTTP`() {
        withNonGitServer { url, seen ->
            assertThrows(PushFailedException::class.java) {
                trackingPusher().push(PushTarget(url, PushAuth.Bearer("tok")), spec { file("a.txt") })
            }
            assertEquals("Bearer tok", seen.first())
        }
        assertWorkDirectoryGone()
    }

    @Test
    fun `a token over a non-HTTP transport fails`() {
        val (_, target) = bareRemote()
        val bearer = target.copy(auth = PushAuth.Bearer("t"))
        assertThrows(PushFailedException::class.java) { trackingPusher().push(bearer, spec { file("a.txt") }) }
        assertWorkDirectoryGone()
    }

    @Test
    fun `nothing is created under the temp root besides the work directory`() {
        val (_, target) = bareRemote()
        trackingPusher().push(target, spec { file("a.txt") })
        val left = Files
            .list(tmp)
            .use { stream -> stream.map { it.fileName.toString() }.toList() }
        assertEquals(listOf("remote.git"), left)
    }

    /** Answers every request with [status] and a Location to [location]; [block] gets the clone URL. */
    private fun withRedirectingServer(
        status: Int,
        location: (String) -> String,
        block: (String) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.readBytes()
            exchange.responseHeaders.add("Location", location(exchange.requestURI.toString()))
            exchange.sendResponseHeaders(status, -1)
            exchange.close()
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}/g/r.git")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `a redirect fails the push and the redirect target receives nothing`() {
        listOf(301, 302, 307, 308).forEach { status ->
            val seen = CopyOnWriteArrayList<String>()
            val targetServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            targetServer.createContext("/") { exchange ->
                seen.add("${exchange.requestMethod} ${exchange.requestURI} ${exchange.requestHeaders.getFirst("Authorization")}")
                exchange.sendResponseHeaders(404, -1)
                exchange.close()
            }
            targetServer.start()
            try {
                val redirectedTo = "http://127.0.0.1:${targetServer.address.port}"
                listOf<PushAuth>(PushAuth.Bearer("tok"), auth).forEach { pushAuth ->
                    withRedirectingServer(status, { redirectedTo + it }) { url ->
                        assertThrows(PushFailedException::class.java, {
                            trackingPusher().push(PushTarget(url, pushAuth), spec { file("a.txt") })
                        }, "status $status")
                    }
                }
            } finally {
                targetServer.stop(0)
            }
            assertTrue(seen.isEmpty(), "status $status: the redirect target saw $seen")
        }
    }
}
