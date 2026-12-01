package org.octopusden.octopus.vcsfacade.service

import org.springframework.web.multipart.MultipartFile
import java.nio.file.Files
import java.nio.file.Path

/**
 * Stores an uploaded zip in a temporary file and checks it, so its bytes never sit on the heap. The file is deleted
 * when the returned [ValidatedZip] is closed, and at once when the check fails or storing it does.
 */
class UploadedZips(
    private val tempDir: Path,
    private val validator: ContentValidator,
) {
    /**
     * @throws org.octopusden.octopus.vcsfacade.client.common.exception.InvalidContentException see [ContentValidator.validate]
     * @throws org.octopusden.octopus.vcsfacade.exception.ContentTooLargeException see [ContentValidator.validate]
     */
    fun validate(content: MultipartFile): ValidatedZip {
        val file = Files.createTempFile(tempDir, FILE_PREFIX, ".zip")
        var handedOver = false
        try {
            content.transferTo(file)
            return validator.validate(file).also { handedOver = true }
        } finally {
            if (!handedOver) Files.deleteIfExists(file)
        }
    }

    companion object {
        const val FILE_PREFIX = "provisioning-content-"
    }
}
