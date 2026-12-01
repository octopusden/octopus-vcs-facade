package org.octopusden.octopus.vcsfacade.service

import org.octopusden.octopus.vcsfacade.client.common.exception.InvalidContentException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SeekableByteChannel

/**
 * Counts the entries of a zip's central directory without reading them into memory, so a zip that lists a million
 * entries (all pointing at one local header) is refused before the zip library allocates one object per entry.
 *
 * The directory is found the way the zip library finds it (the ZIP64 record when a ZIP64 locator is present,
 * otherwise the end-of-central-directory record) and walked header by header until the signature stops, as the zip
 * library walks it. Neither the entry count nor the directory size the records state is trusted. A structure that
 * cannot be followed is left to the zip library, which then fails as it would anyway.
 */
internal class CentralDirectoryScan(
    private val maxEntries: Int,
) {
    /**
     * @throws InvalidContentException when the central directory holds more than the allowed number of entries
     */
    fun check(source: ZipSource) {
        try {
            source.open().use { check(it) }
        } catch (expected: IOException) {
            // Left to the zip library, which fails on it too.
        }
    }

    internal fun check(channel: SeekableByteChannel) {
        val size = channel.size()
        val directory = locate(channel, size) ?: return
        var position = directory.offset
        var count = 0
        while (position + HEADER_SIZE <= size) {
            val header = read(channel, position, HEADER_SIZE) ?: return
            if (header.getInt(0) != HEADER_SIGNATURE) return
            if (++count > maxEntries) throw InvalidContentException("The zip has more than $maxEntries entries")
            position += HEADER_SIZE + header.getShort(NAME_LENGTH).toUShort().toInt() +
                header.getShort(EXTRA_LENGTH).toUShort().toInt() + header.getShort(COMMENT_LENGTH).toUShort().toInt()
        }
    }

    private class Directory(
        val offset: Long,
    )

    private fun locate(
        channel: SeekableByteChannel,
        size: Long,
    ): Directory? {
        val tailStart = maxOf(0L, size - MAX_TAIL)
        val tail = read(channel, tailStart, (size - tailStart).toInt()) ?: return null
        val record = (tail.limit() - END_RECORD_SIZE downTo 0).firstOrNull { tail.getInt(it) == END_SIGNATURE } ?: return null
        val endRecord = tailStart + record
        // Chosen exactly as Commons Compress chooses it (ZipFile.positionAtCentralDirectory): a ZIP64 locator right
        // before the end record wins, whatever the end record says; otherwise the end record's offset, corrected for
        // data in front of the zip the way the library corrects it.
        val locator = read(channel, endRecord - LOCATOR_SIZE, LOCATOR_SIZE)
        if (locator != null && locator.getInt(0) == LOCATOR_SIGNATURE) return zip64(channel, locator)
        val offset = tail.getInt(record + END_DIRECTORY_OFFSET).toUInt().toLong()
        val length = tail.getInt(record + END_DIRECTORY_SIZE).toUInt().toLong()
        return Directory(offset + maxOf(endRecord - length - offset, 0L))
    }

    /** The ZIP64 record the [locator] points at. */
    private fun zip64(
        channel: SeekableByteChannel,
        locator: ByteBuffer,
    ): Directory? {
        val record = read(channel, locator.getLong(LOCATOR_RECORD_OFFSET), ZIP64_RECORD_SIZE) ?: return null
        if (record.getInt(0) != ZIP64_SIGNATURE) return null
        return Directory(record.getLong(ZIP64_DIRECTORY_OFFSET))
    }

    /** [length] bytes from [position], little-endian, or `null` when they are not all there. */
    private fun read(
        channel: SeekableByteChannel,
        position: Long,
        length: Int,
    ): ByteBuffer? {
        if (position < 0 || length < 0 || position + length > channel.size()) return null
        val buffer = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN)
        try {
            channel.position(position)
            while (buffer.hasRemaining()) if (channel.read(buffer) < 0) return null
        } catch (expected: IOException) {
            return null
        }
        buffer.flip()
        return buffer
    }

    private companion object {
        const val HEADER_SIGNATURE = 0x02014b50
        const val END_SIGNATURE = 0x06054b50
        const val LOCATOR_SIGNATURE = 0x07064b50
        const val ZIP64_SIGNATURE = 0x06064b50
        const val HEADER_SIZE = 46
        const val NAME_LENGTH = 28
        const val EXTRA_LENGTH = 30
        const val COMMENT_LENGTH = 32
        const val END_RECORD_SIZE = 22
        const val END_DIRECTORY_SIZE = 12
        const val END_DIRECTORY_OFFSET = 16
        const val LOCATOR_SIZE = 20
        const val LOCATOR_RECORD_OFFSET = 8
        const val ZIP64_RECORD_SIZE = 56
        const val ZIP64_DIRECTORY_OFFSET = 48

        /** The end record, at most 22 bytes plus a comment of at most 65,535. */
        const val MAX_TAIL = 22 + 65_535
    }
}
