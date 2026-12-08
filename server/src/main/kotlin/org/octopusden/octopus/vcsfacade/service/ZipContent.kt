package org.octopusden.octopus.vcsfacade.service

import org.apache.commons.compress.archivers.zip.ZipFile
import java.io.InputStream

/**
 * One file or symlink of a checked zip.
 *
 * @property path the normalised path, `/` separated, relative to the repository root
 * @property size the uncompressed size; for a symlink the length of its target
 */
data class ZipContentEntry(
    val path: String,
    val type: Type,
    val size: Long,
) {
    enum class Type {
        REGULAR,
        EXECUTABLE,
        SYMLINK,
    }
}

/**
 * A zip that passed the checks of [ContentValidator]: every entry is safe to turn into a repository file.
 *
 * It reads from the file the upload was stored in, so nothing of it stays on the heap. Closing it deletes that
 * file; use it in `use { }` so the file goes in every outcome.
 */
class ValidatedZip internal constructor(
    private val source: ZipSource,
    val entries: List<ZipContentEntry>,
    private val namesInZip: Map<String, String>,
) : AutoCloseable {
    /**
     * Reads every file and symlink in turn; for a symlink the stream holds its target.
     */
    fun forEachFile(action: (ZipContentEntry, InputStream) -> Unit) {
        ZipFile.builder().setSeekableByteChannel(source.open()).get().use { zip ->
            entries.forEach { entry ->
                val zipEntry = checkNotNull(zip.getEntry(namesInZip.getValue(entry.path))) { "Entry '${entry.path}' vanished" }
                zip.getInputStream(zipEntry).use { action(entry, it) }
            }
        }
    }

    override fun close() = source.release()
}
