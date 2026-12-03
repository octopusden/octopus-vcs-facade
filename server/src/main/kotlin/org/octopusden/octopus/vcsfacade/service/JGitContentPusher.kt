package org.octopusden.octopus.vcsfacade.service

import org.eclipse.jgit.api.Git
import org.eclipse.jgit.dircache.DirCache
import org.eclipse.jgit.dircache.DirCacheEntry
import org.eclipse.jgit.lib.CommitBuilder
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.NullProgressMonitor
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.transport.RemoteRefUpdate
import org.eclipse.jgit.transport.Transport
import org.eclipse.jgit.transport.TransportHttp
import org.eclipse.jgit.transport.URIish
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider
import org.octopusden.octopus.vcsfacade.service.ZipContentEntry.Type
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset

/**
 * Builds the commit from the zip entries in a throw-away bare repository on disk, with no working tree, and
 * pushes it with JGit.
 *
 * The repository lives in a fresh directory under the JVM temp directory. The upload is read from its own
 * temporary file and each blob is streamed from its zip entry into the object store; nothing is unpacked. The
 * directory is deleted in every outcome.
 *
 * HTTP redirects are not followed (the repository's `http.followRedirects` is `false`): a redirect fails the push,
 * so the credential and the pack go only where the target says.
 *
 * The commit has no parent, the configured author and committer, and the exact modes of the zip (regular,
 * executable, symlink). The push creates the branch and nothing else: the expected old value is none and it is
 * never forced. The commit is pushed by its object id, so no local branch is created and the branch name is only
 * ever sent to the remote.
 *
 * @param clock gives the time of the commit (UTC); the same content, message and second make the same commit id
 * @param workDirectory makes the directory the bare repository is created in
 */
class JGitContentPusher(
    private val authorName: String,
    private val authorEmail: String,
    private val clock: () -> Instant = Instant::now,
    private val workDirectory: () -> Path = { Files.createTempDirectory("provisioning-") },
) : ContentPusher {
    // JGit and the transports fail with several kinds of exception; none of them is a rejection by the remote.
    @Suppress("TooGenericExceptionCaught")
    override fun push(
        target: PushTarget,
        commit: CommitSpec,
    ) {
        // CreateRequestChecks rejects such names first; this keeps the class safe on its own.
        val ref = Constants.R_HEADS + commit.branch
        require(Repository.isValidRefName(ref)) { "The branch is not a valid branch name" }
        var directory: Path? = null
        try {
            directory = workDirectory()
            Git
                .init()
                .setBare(true)
                .setDirectory(directory.toFile())
                .call()
                .use { git ->
                    val repository = git.repository
                    val commitId = writeCommit(repository, commit)
                    pushTo(repository, target, commitId, ref)
                }
        } catch (e: PushRejectedException) {
            throw e
        } catch (e: PushFailedException) {
            throw e
        } catch (e: Exception) {
            throw PushFailedException("The push failed: ${e.message}", e)
        } finally {
            directory?.let { remove(it) }
        }
    }

    private fun remove(directory: Path) {
        if (!directory.toFile().deleteRecursively()) log.warn("Could not remove the work directory {}", directory)
    }

    private fun writeCommit(
        repository: Repository,
        commit: CommitSpec,
    ): ObjectId =
        repository.newObjectInserter().use { inserter ->
            val dirCache = DirCache.newInCore()
            val builder = dirCache.builder()
            commit.content.forEachFile { entry, stream ->
                val blob = inserter.insert(Constants.OBJ_BLOB, entry.size, stream)
                val dirCacheEntry = DirCacheEntry(entry.path)
                dirCacheEntry.fileMode = when (entry.type) {
                    Type.REGULAR -> FileMode.REGULAR_FILE
                    Type.EXECUTABLE -> FileMode.EXECUTABLE_FILE
                    Type.SYMLINK -> FileMode.SYMLINK
                }
                dirCacheEntry.setObjectId(blob)
                dirCacheEntry.setLength(entry.size)
                builder.add(dirCacheEntry)
            }
            builder.finish()
            val person = PersonIdent(authorName, authorEmail, clock(), ZoneOffset.UTC)
            val commitId = inserter.insert(
                CommitBuilder().apply {
                    setTreeId(dirCache.writeTree(inserter))
                    author = person
                    committer = person
                    message = commit.message
                },
            )
            inserter.flush()
            commitId
        }

    private fun pushTo(
        repository: Repository,
        target: PushTarget,
        commitId: ObjectId,
        ref: String,
    ) {
        // The clone link may carry the user name of whoever asked the provider; the credential is sent as such.
        val uri = URIish(target.cloneUrl).setUser(null).setPass(null)
        // A redirect would send the credential, and the pack, to a host nobody checked: fail instead of following.
        repository.config.setString(HTTP_SECTION, null, FOLLOW_REDIRECTS_KEY, "false")
        Transport.open(repository, uri).use { transport ->
            transport.timeout = TIMEOUT_SECONDS
            when (val auth = target.auth) {
                is PushAuth.Basic -> transport.credentialsProvider = UsernamePasswordCredentialsProvider(auth.username, auth.password)
                is PushAuth.Bearer -> {
                    val http =
                        transport as? TransportHttp
                            ?: throw PushFailedException("A token needs an HTTP clone URL, not '$uri'")
                    http.additionalHeaders = mapOf("Authorization" to "Bearer ${auth.token}")
                }
            }
            // Create-only: expect the branch not to exist, never force.
            // The source is the commit id (no source ref), so the branch name is never resolved against local refs.
            val update = RemoteRefUpdate(repository, null, commitId, ref, false, null, ObjectId.zeroId())
            val result = transport.push(NullProgressMonitor.INSTANCE, listOf(update))
            log.debug("Push of a new branch ended with status {}", update.status)
            checkStatus(update, result.messages)
        }
    }

    private fun checkStatus(
        update: RemoteRefUpdate,
        serverMessages: String,
    ) {
        val message = update.message?.let { ": $it" }.orEmpty()
        val server = serverMessages.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
        val detail = "${update.status}$message$server"
        when (update.status) {
            RemoteRefUpdate.Status.OK -> Unit
            RemoteRefUpdate.Status.REJECTED_NONFASTFORWARD,
            RemoteRefUpdate.Status.REJECTED_NODELETE,
            RemoteRefUpdate.Status.REJECTED_REMOTE_CHANGED,
            RemoteRefUpdate.Status.REJECTED_OTHER_REASON,
            // Two identical creates within a second build the same commit id; if the other push landed first, the
            // branch exists and holds exactly this commit, which the caller settles as any taken branch.
            RemoteRefUpdate.Status.UP_TO_DATE,
            -> throw PushRejectedException(detail)
            else -> throw PushFailedException("The push ended with status $detail")
        }
    }

    companion object {
        private const val TIMEOUT_SECONDS = 120
        private const val HTTP_SECTION = "http"
        private const val FOLLOW_REDIRECTS_KEY = "followRedirects"
        private val log = LoggerFactory.getLogger(JGitContentPusher::class.java)
    }
}
