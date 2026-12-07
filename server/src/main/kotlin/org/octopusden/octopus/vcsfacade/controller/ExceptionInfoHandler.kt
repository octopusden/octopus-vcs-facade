package org.octopusden.octopus.vcsfacade.controller

import org.octopusden.octopus.vcsfacade.client.common.dto.ErrorResponse
import org.octopusden.octopus.vcsfacade.client.common.dto.RetryResponse
import org.octopusden.octopus.vcsfacade.client.common.dto.VcsFacadeErrorCode
import org.octopusden.octopus.vcsfacade.client.common.exception.ArgumentsNotCompatibleException
import org.octopusden.octopus.vcsfacade.client.common.exception.InvalidRequestIdException
import org.octopusden.octopus.vcsfacade.client.common.exception.NotFoundException
import org.octopusden.octopus.vcsfacade.exception.InvalidSignatureException
import org.octopusden.octopus.vcsfacade.exception.JobProcessingException
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.core.annotation.Order
import org.springframework.http.HttpStatus
import org.springframework.web.HttpMediaTypeNotSupportedException
import org.springframework.web.HttpRequestMethodNotSupportedException
import org.springframework.web.bind.annotation.ControllerAdvice
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.ResponseBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.servlet.resource.NoResourceFoundException
import org.octopusden.octopus.infrastructure.bitbucket.client.exception.NotFoundException as BitBucketNotFoundException
import org.octopusden.octopus.infrastructure.gitea.client.exception.NotFoundException as GiteaNotFoundException

@ControllerAdvice
class ExceptionInfoHandler {
    @ExceptionHandler(JobProcessingException::class)
    @ResponseStatus(HttpStatus.ACCEPTED)
    @ResponseBody
    fun handleJobProcessing(exception: JobProcessingException): RetryResponse {
        log.debug("Request {} is processing", exception.requestId)
        return RetryResponse(exception.retryAfter, exception.requestId)
    }

    @ExceptionHandler(NotFoundException::class, GiteaNotFoundException::class, BitBucketNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    @ResponseBody
    fun handleNotFound(exception: Exception) = handleError(VcsFacadeErrorCode.NOT_FOUND, exception)

    @ExceptionHandler(ArgumentsNotCompatibleException::class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    @ResponseBody
    fun handleArgumentsNotCompatible(exception: ArgumentsNotCompatibleException) =
        handleError(VcsFacadeErrorCode.ARGUMENTS_NOT_COMPATIBLE, exception)

    @ExceptionHandler(InvalidSignatureException::class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    @ResponseBody
    fun handleInvalidSignature(exception: InvalidSignatureException) = handleError(VcsFacadeErrorCode.OTHER, exception)

    @ExceptionHandler(InvalidRequestIdException::class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    @ResponseBody
    fun handleInvalidRequestId(exception: InvalidRequestIdException) = handleError(VcsFacadeErrorCode.OTHER, exception)

    // A path or method nothing is mapped to: without these the catch-all below answers 500, so a switched-off
    // endpoint would not look absent. The code is OTHER, not NOT_FOUND: clients read NOT_FOUND as "the repository
    // (tag, commit) does not exist", and an absent endpoint says nothing about that.
    @ExceptionHandler(NoResourceFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    @ResponseBody
    fun handleNoResource(exception: NoResourceFoundException) = ErrorResponse(VcsFacadeErrorCode.OTHER, exception.message ?: "Not Found")

    @ExceptionHandler(HttpRequestMethodNotSupportedException::class)
    @ResponseStatus(HttpStatus.METHOD_NOT_ALLOWED)
    @ResponseBody
    fun handleMethodNotSupported(exception: HttpRequestMethodNotSupportedException) =
        ErrorResponse(VcsFacadeErrorCode.OTHER, exception.message ?: "Method Not Allowed")

    // A body of another media type, or none (the create takes only multipart/form-data): a caller's mistake, not the
    // catch-all's 500.
    @ExceptionHandler(HttpMediaTypeNotSupportedException::class)
    @ResponseStatus(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
    @ResponseBody
    fun handleMediaTypeNotSupported(exception: HttpMediaTypeNotSupportedException) =
        ErrorResponse(VcsFacadeErrorCode.OTHER, exception.message ?: "Unsupported Media Type")

    @ExceptionHandler(Exception::class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    @ResponseBody
    @Order(100)
    fun handleException(exception: Exception) = handleError(VcsFacadeErrorCode.OTHER, exception)

    companion object {
        private val log: Logger = LoggerFactory.getLogger(ExceptionInfoHandler::class.java)

        private fun handleError(
            errorCode: VcsFacadeErrorCode,
            exception: Exception,
        ) = ErrorResponse(
            errorCode,
            exception.message ?: errorCode.defaultMessage,
        ).also {
            log.error(it.errorMessage, exception)
        }
    }
}
