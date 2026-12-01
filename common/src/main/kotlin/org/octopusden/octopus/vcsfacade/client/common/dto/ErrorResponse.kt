package org.octopusden.octopus.vcsfacade.client.common.dto

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude

@JsonIgnoreProperties(ignoreUnknown = true)
data class ErrorResponse
    @JvmOverloads
    constructor(
        val errorCode: VcsFacadeErrorCode,
        val errorMessage: String,
        /**
         * The repository state a `REPOSITORY_EXISTS` or `REPOSITORY_CONFLICT` answer was decided from. Left out of
         * the body when there is none, so the bodies of all other errors stay as they were.
         */
        @get:JsonInclude(JsonInclude.Include.NON_NULL)
        val repositoryState: RepositoryState? = null,
    ) {
        /**
         * The `copy` of the class before [repositoryState] was added, kept for binary compatibility with consumers
         * compiled against it. Hidden from Kotlin sources, which use the generated three-parameter `copy`.
         */
        @Deprecated("Binary compatibility only", level = DeprecationLevel.HIDDEN)
        fun copy(
            errorCode: VcsFacadeErrorCode = this.errorCode,
            errorMessage: String = this.errorMessage,
        ): ErrorResponse = ErrorResponse(errorCode, errorMessage, repositoryState)
    }
