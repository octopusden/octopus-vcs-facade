package org.octopusden.octopus.vcsfacade.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.octopusden.octopus.vcsfacade.client.common.exception.InvalidContentException
import org.octopusden.octopus.vcsfacade.exception.ContentTooLargeException
import org.springframework.mock.web.MockMultipartFile
import org.springframework.web.multipart.MultipartFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

class UploadedZipsTest {
    @TempDir
    lateinit var dir: Path

    private val zips get() = UploadedZips(dir, ContentValidator(maxContentBytes = 1024 * 1024))

    private fun upload(bytes: ByteArray) = MockMultipartFile("content", "content.zip", "application/zip", bytes)

    private fun leftovers() = Files.list(dir).use { it.count() }

    @Test
    fun `a valid zip is kept in a temporary file until it is closed`() {
        val validated = zips.validate(upload(TestZips.zip { file("a.txt", "hello") }))
        assertEquals(1, leftovers())
        val read = mutableMapOf<String, String>()
        validated.forEachFile { entry, stream -> read[entry.path] = String(stream.readBytes()) }
        assertEquals(mapOf("a.txt" to "hello"), read)
        validated.close()
        assertEquals(0, leftovers())
    }

    @Test
    fun `the file is gone after a rejected zip, a zip that is too large, and a failed store`() {
        assertThrows(InvalidContentException::class.java) { zips.validate(upload(TestZips.zip { file(".git/config") })) }
        assertEquals(0, leftovers())
        assertThrows(InvalidContentException::class.java) { zips.validate(upload("not a zip".toByteArray())) }
        assertEquals(0, leftovers())
        assertThrows(ContentTooLargeException::class.java) {
            UploadedZips(dir, ContentValidator(maxContentBytes = 10)).validate(upload(TestZips.zip { file("a.txt") }))
        }
        assertEquals(0, leftovers())
        val broken = mock(MultipartFile::class.java)
        doThrow(IOException("disk full")).`when`(broken).transferTo(org.mockito.ArgumentMatchers.any(Path::class.java))
        assertThrows(IOException::class.java) { zips.validate(broken) }
        assertEquals(0, leftovers())
    }

    @Test
    fun `the file is gone when the work on a valid zip throws`() {
        assertThrows(IllegalStateException::class.java) {
            zips.validate(upload(TestZips.zip { file("a.txt") })).use { throw IllegalStateException("not implemented") }
        }
        assertEquals(0, leftovers())
    }
}
