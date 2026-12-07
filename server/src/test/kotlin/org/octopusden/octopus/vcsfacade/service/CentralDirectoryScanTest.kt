package org.octopusden.octopus.vcsfacade.service

import org.apache.commons.compress.archivers.zip.Zip64Mode
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.octopusden.octopus.vcsfacade.client.common.exception.InvalidContentException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path

class CentralDirectoryScanTest {
    private fun scan(
        bytes: ByteArray,
        maxEntries: Int,
    ) = CentralDirectoryScan(maxEntries).check(SeekableInMemoryByteChannel(bytes))

    private fun entries(
        count: Int,
        zip64: Boolean = false,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        ZipArchiveOutputStream(out).use { zip ->
            if (zip64) zip.setUseZip64(Zip64Mode.Always)
            (1..count).forEach {
                zip.putArchiveEntry(ZipArchiveEntry("f$it.txt"))
                zip.write("x".toByteArray())
                zip.closeArchiveEntry()
            }
        }
        return out.toByteArray()
    }

    /** How many entries Commons Compress itself reads, or 0 when it refuses the zip. */
    private fun libraryEntries(bytes: ByteArray): Int =
        try {
            ZipFile
                .builder()
                .setSeekableByteChannel(SeekableInMemoryByteChannel(bytes))
                .get()
                .use { it.entries.toList().size }
        } catch (expected: IOException) {
            0
        }

    private fun buffer(bytes: ByteArray) = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

    private fun endRecord(bytes: ByteArray) = (bytes.size - 22 downTo 0).first { buffer(bytes).getInt(it) == 0x06054b50 }

    @Test
    fun `a zip with more entries than allowed is refused, one at the limit is not`() {
        val exception = assertThrows(InvalidContentException::class.java) { scan(entries(6), maxEntries = 5) }
        assertTrue(exception.message!!.contains("more than 5 entries"), exception.message)
        scan(entries(5), maxEntries = 5)
    }

    @Test
    fun `an end record that states fewer entries than the directory holds does not fool the count`() {
        val bytes = entries(6)
        val end = endRecord(bytes)
        buffer(bytes).putShort(end + 8, 1).putShort(end + 10, 1)
        assertThrows(InvalidContentException::class.java) { scan(bytes, maxEntries = 3) }
    }

    @Test
    fun `a central directory that repeats one header many times is refused`() {
        val bytes = entries(1)
        val end = endRecord(bytes)
        val directoryOffset = buffer(bytes).getInt(end + 16)
        val directorySize = buffer(bytes).getInt(end + 12)
        val directory = bytes.copyOfRange(directoryOffset, directoryOffset + directorySize)
        val repeated = ByteArrayOutputStream()
            .apply {
                write(bytes, 0, directoryOffset)
                repeat(1000) { write(directory) }
                write(bytes, end, bytes.size - end)
            }.toByteArray()
        buffer(repeated).putInt(repeated.size - (bytes.size - end) + 12, directorySize * 1000)
        assertThrows(InvalidContentException::class.java) { scan(repeated, maxEntries = 100) }
    }

    @Test
    fun `the zip64 records are followed when the end record is saturated`() {
        val bytes = entries(6, zip64 = true)
        val end = endRecord(bytes)
        buffer(bytes)
            .putInt(end + 12, -1)
            .putInt(end + 16, -1)
            .putShort(end + 8, -1)
            .putShort(end + 10, -1)
        assertThrows(InvalidContentException::class.java) { scan(bytes, maxEntries = 5) }
        scan(bytes, maxEntries = 6)
    }

    @Test
    fun `a declared directory size of 0 does not hide the headers the library would read`() {
        // Ordinary record: the library starts at end record - size, so a size of 0 makes it read no headers at all.
        val plain = entries(6)
        buffer(plain).putInt(endRecord(plain) + 12, 0)
        scan(plain, maxEntries = 5)
        assertEquals(0, libraryEntries(plain))

        val zip64 = entries(6, zip64 = true)
        val end = endRecord(zip64)
        buffer(zip64)
            .putInt(end + 12, -1)
            .putInt(end + 16, -1)
            .putShort(end + 8, -1)
            .putShort(end + 10, -1)
        val record = (zip64.size - 56 downTo 0).first { buffer(zip64).getInt(it) == 0x06064b50 }
        buffer(zip64).putLong(record + 40, 0)
        assertThrows(InvalidContentException::class.java) { scan(zip64, maxEntries = 5) }
    }

    @Test
    fun `a ZIP64 locator is followed even when the ordinary end record is not saturated`() {
        // The library takes the ZIP64 record whenever its locator is there, so pointing the ordinary record elsewhere
        // must not hide the headers.
        val bytes = entries(6, zip64 = true)
        val end = endRecord(bytes)
        buffer(bytes)
            .putInt(end + 16, 0)
            .putInt(end + 12, 0)
            .putShort(end + 8, 1)
            .putShort(end + 10, 1)
        assertThrows(InvalidContentException::class.java) { scan(bytes, maxEntries = 5) }
        assertEquals(6, libraryEntries(bytes))
    }

    @Test
    fun `the ordinary offset is corrected for data in front of the zip as the library does`() {
        // A stub in front shifts everything; the end record's offset still counts from the zip's own start.
        val zip = entries(6)
        val shifted = ByteArray(100) + zip
        assertThrows(InvalidContentException::class.java) { scan(shifted, maxEntries = 5) }
        scan(shifted, maxEntries = 6)
    }

    @Test
    fun `what cannot be followed is left to the zip library`() {
        scan(ByteArray(0), maxEntries = 1)
        scan("this is not a zip".toByteArray(), maxEntries = 1)
        val saturatedWithoutZip64 = entries(3)
        val end = endRecord(saturatedWithoutZip64)
        buffer(saturatedWithoutZip64).putInt(end + 16, -1)
        scan(saturatedWithoutZip64, maxEntries = 1)
        // A wrong offset is corrected by the library from the size, so it still reads every central header (and only
        // then fails on the shifted local headers): the headers are counted first, as the library would allocate them.
        val brokenOffset = entries(3)
        buffer(brokenOffset).putInt(endRecord(brokenOffset) + 16, 5)
        assertThrows(InvalidContentException::class.java) { scan(brokenOffset, maxEntries = 1) }
    }

    @Test
    fun `a ZIP64 directory offset of -1 is refused as invalid content, not as a library failure`(
        @TempDir dir: Path,
    ) {
        val bytes = entries(3, zip64 = true)
        val record = (bytes.size - 56 downTo 0).first { buffer(bytes).getInt(it) == 0x06064b50 }
        buffer(bytes).putLong(record + 48, -1L)
        // the scan only counts headers; it must not trip over the offset itself
        scan(bytes, maxEntries = 5)
        // On a file the library seeks to the offset and fails with an IllegalArgumentException, not an IOException.
        val file = Files.write(dir.resolve("zip64.zip"), bytes)
        assertThrows(IllegalArgumentException::class.java) {
            ZipFile
                .builder()
                .setPath(file)
                .get()
                .close()
        }
        val exception = assertThrows(InvalidContentException::class.java) { ContentValidator(1024 * 1024).validate(file) }
        assertEquals("The content is not a zip file that can be opened", exception.message)
    }

    @Test
    fun `the validator refuses the zip through the scan`() {
        val validator = ContentValidator(1024 * 1024, 3, 1000)
        assertThrows(InvalidContentException::class.java) { validator.validate(entries(4)) }
        validator.validate(entries(3))
    }
}
