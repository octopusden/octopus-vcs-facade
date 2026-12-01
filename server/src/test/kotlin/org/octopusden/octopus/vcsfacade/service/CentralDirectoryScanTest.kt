package org.octopusden.octopus.vcsfacade.service

import org.apache.commons.compress.archivers.zip.Zip64Mode
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.octopusden.octopus.vcsfacade.client.common.exception.InvalidContentException
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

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
        val plain = entries(6)
        buffer(plain).putInt(endRecord(plain) + 12, 0)
        assertThrows(InvalidContentException::class.java) { scan(plain, maxEntries = 5) }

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
    fun `what cannot be followed is left to the zip library`() {
        scan(ByteArray(0), maxEntries = 1)
        scan("this is not a zip".toByteArray(), maxEntries = 1)
        val saturatedWithoutZip64 = entries(3)
        val end = endRecord(saturatedWithoutZip64)
        buffer(saturatedWithoutZip64).putInt(end + 16, -1)
        scan(saturatedWithoutZip64, maxEntries = 1)
        val brokenOffset = entries(3)
        buffer(brokenOffset).putInt(endRecord(brokenOffset) + 16, 5)
        scan(brokenOffset, maxEntries = 1)
    }

    @Test
    fun `the validator refuses the zip through the scan`() {
        val validator = ContentValidator(1024 * 1024, 3, 1000)
        assertThrows(InvalidContentException::class.java) { validator.validate(entries(4)) }
        validator.validate(entries(3))
    }
}
