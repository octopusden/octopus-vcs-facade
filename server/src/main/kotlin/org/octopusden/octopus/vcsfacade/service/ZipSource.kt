package org.octopusden.octopus.vcsfacade.service

import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel
import org.octopusden.octopus.vcsfacade.client.common.exception.InvalidContentException
import java.io.IOException
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.Path

/**
 * Where the bytes of an uploaded zip are read from, as often as needed: a file for the real thing, bytes in tests.
 */
internal interface ZipSource {
    val size: Long

    fun open(): SeekableByteChannel

    /** Frees what the source holds; for a file, deletes it. */
    fun release()

    class OfFile(
        private val path: Path,
    ) : ZipSource {
        override val size get() = Files.size(path)

        override fun open(): SeekableByteChannel = Files.newByteChannel(path)

        override fun release() {
            Files.deleteIfExists(path)
        }
    }

    class OfBytes(
        private val bytes: ByteArray,
    ) : ZipSource {
        override val size get() = bytes.size.toLong()

        override fun open(): SeekableByteChannel = SeekableInMemoryByteChannel(bytes)

        override fun release() = Unit
    }
}

/** The zip library over [this]; what is not a zip, or cannot be read, is `InvalidContentException`. */
internal fun ZipSource.openZip(): ZipFile {
    val channel = try {
        open()
    } catch (expected: IOException) {
        throw InvalidContentException("The content cannot be read")
    }
    return try {
        ZipFile.builder().setSeekableByteChannel(channel).get()
    } catch (expected: IOException) {
        notOpenable(channel)
    } catch (expected: IllegalArgumentException) {
        // Commons Compress passes a ZIP64 directory offset it cannot seek to (such as -1) on to the channel as it is.
        notOpenable(channel)
    }
}

private fun notOpenable(channel: SeekableByteChannel): Nothing {
    channel.close()
    throw InvalidContentException("The content is not a zip file that can be opened")
}
