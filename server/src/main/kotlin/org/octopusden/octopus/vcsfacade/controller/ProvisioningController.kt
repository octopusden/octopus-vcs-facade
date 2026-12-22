package org.octopusden.octopus.vcsfacade.controller

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.ExampleObject
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.media.SchemaProperty
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.security.SecurityScheme
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.servlet.http.HttpServletRequest
import org.octopusden.octopus.vcsfacade.client.common.dto.CreateRepositoryResult
import org.octopusden.octopus.vcsfacade.client.common.dto.ErrorResponse
import org.octopusden.octopus.vcsfacade.client.common.dto.GroupExistence
import org.octopusden.octopus.vcsfacade.client.common.dto.RepositoryState
import org.octopusden.octopus.vcsfacade.client.common.exception.InvalidContentException
import org.octopusden.octopus.vcsfacade.config.ProvisioningWebConfig
import org.octopusden.octopus.vcsfacade.security.ConditionalOnProvisioningEnabled
import org.octopusden.octopus.vcsfacade.service.CreateRequest
import org.octopusden.octopus.vcsfacade.service.CreateRequestChecks
import org.octopusden.octopus.vcsfacade.service.ProvisioningTarget
import org.octopusden.octopus.vcsfacade.service.ProvisioningTargetResolver
import org.octopusden.octopus.vcsfacade.service.RepositoryCreator
import org.octopusden.octopus.vcsfacade.service.UploadedZips
import org.octopusden.octopus.vcsfacade.service.VcsServiceProvisioningProvider
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestAttribute
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RequestPart
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile

/**
 * Repository provisioning; exists only when `vcs-facade.provisioning.enabled=true`.
 *
 * Every call first needs the `CREATE_REPOSITORIES` permission, then a target on a VCS service that has a provisioning credential.
 */
@RestController
@RequestMapping("rest/api/2")
@ConditionalOnProvisioningEnabled
@Tag(name = "Repository provisioning", description = "Reads and create for the component provisioning service")
// Declared here, not globally, so the scheme appears in the API description only when provisioning is enabled.
@SecurityScheme(name = ProvisioningController.BEARER_AUTH, type = SecuritySchemeType.HTTP, scheme = "bearer", bearerFormat = "JWT")
// Error responses of the read operations. The create declares its own 400 and 500, which replace these for it.
@ApiResponses(
    ApiResponse(
        responseCode = "400",
        description = "INVALID_REQUEST: the sshUrl is missing, no configured VCS service supports it, or its project or " +
            "organisation is not a plain key or name (several path segments, `.` or `..`, a percent escape, a personal project)",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    ),
    ApiResponse(
        responseCode = "401",
        description = "UNAUTHORIZED: no token, or the token is rejected",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    ),
    ApiResponse(
        responseCode = "403",
        description = "FORBIDDEN: the token lacks the CREATE_REPOSITORIES permission; or TARGET_NOT_ALLOWED: " +
            "the VCS service has no provisioning credential",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    ),
    ApiResponse(
        responseCode = "500",
        description = "The VCS could not be read (error code OTHER)",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    ),
)
class ProvisioningController(
    private val provisioningTargetResolver: ProvisioningTargetResolver,
    private val uploadedZips: UploadedZips,
    private val repositoryCreator: RepositoryCreator,
) {
    @Operation(
        summary = "Check whether the project or organisation of a repository exists",
        description = "Takes a repository SSH URL and checks its Bitbucket project or Gitea organisation. " +
            "A missing group is a normal answer (`exists: false`); a failure to read it is an error status, never `exists: false`. " +
            "Requires the CREATE_REPOSITORIES permission.",
        security = [SecurityRequirement(name = BEARER_AUTH)],
    )
    @ApiResponse(responseCode = "200", description = "The group exists or is reported missing by the VCS")
    @GetMapping("groups", produces = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("@permissionEvaluator.hasPermission('CREATE_REPOSITORIES')")
    fun getGroupExistence(
        @Parameter(description = "SSH URL of a repository in the group, as configured for a VCS service", required = true)
        @RequestParam("sshUrl") sshUrl: String,
    ): GroupExistence {
        val target = provisioningTargetResolver.resolve(sshUrl)
        log.info("Check group {} on VCS service {}", target.group, target.service.id)
        return GroupExistence(target.service.groupExists(target.group))
    }

    @Operation(
        summary = "Get the provisioning state of a repository",
        description = "Answers 200 with status MISSING when the VCS reports the repository or its group missing, " +
            "otherwise PRESENT with the description (marker), default branch, whether it has commits and the " +
            "Provisioning-Marker trailer of the root commit. On Bitbucket a repository whose default branch has no " +
            "commits while other branches exist (a push to another branch of an empty repository) answers PRESENT with " +
            "hasCommits true and no root marker or default branch. A failure to read is an error status, never MISSING; " +
            "so is a default branch history longer than 100 pages of the provider's page size. " +
            "Requires the CREATE_REPOSITORIES permission.",
        security = [SecurityRequirement(name = BEARER_AUTH)],
    )
    @ApiResponse(responseCode = "200", description = "The state of the repository, MISSING or PRESENT")
    @GetMapping("repository/state", produces = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("@permissionEvaluator.hasPermission('CREATE_REPOSITORIES')")
    fun getRepositoryState(
        @Parameter(description = "SSH URL of the repository, as configured for a VCS service", required = true)
        @RequestParam("sshUrl") sshUrl: String,
    ): RepositoryState {
        val target = provisioningTargetResolver.resolve(sshUrl)
        log.info("Get the state of repository {}/{} on VCS service {}", target.group, target.repository, target.service.id)
        return target.service.getRepositoryState(target.group, target.repository)
    }

    @Operation(
        summary = "Create a repository, optionally with its first content",
        description = "Takes the repository SSH URL as a query parameter and the marker, default branch, optional commit " +
            "message and optional zip `content` as multipart parts. The checks run in this order and stop at the first " +
            "failure: permission (401, 403), target (400 INVALID_REQUEST for a malformed project or organisation, 403 " +
            "TARGET_NOT_ALLOWED), request (400 INVALID_REQUEST), content " +
            "(400 INVALID_CONTENT, 413), then the create. The create reads the repository and decides from it: a missing " +
            "repository is created with the marker as its description and the branch as its default branch, and the " +
            "content is pushed as one root commit (201); a repository that carries the marker and has no content yet " +
            "gets the push (201), or answers 200 when none is sent; one that already holds the content of this marker " +
            "answers 200; a repository with another description answers 409 REPOSITORY_EXISTS, and one that carries the " +
            "marker but holds other content or another default branch answers 409 REPOSITORY_CONFLICT. A missing " +
            "project or organisation answers 400 INVALID_REQUEST. Whatever the push target lookup, the clone URL check or " +
            "the create call of the VCS fails with answers 500, and only a failed push answers 502. The push does not " +
            "follow HTTP redirects, and it goes only to a clone URL whose scheme, host and port are those of the VCS " +
            "service's configured http-url; otherwise nothing is sent and the answer is 500. After a failed push, " +
            "rejected or lost, the state is read again: the first commit carries this marker: 200; " +
            "still empty and marked: 502; the state cannot be read: 500; another description: 409 REPOSITORY_EXISTS; " +
            "the repository is gone or holds other content: 409 REPOSITORY_CONFLICT. " +
            "A repeat with the same marker but other content answers 200 without pushing, " +
            "since only the marker of the first commit is compared, and the branch is compared only " +
            "while the repository is empty. Nothing is ever forced, overwritten or deleted. The call is safe to repeat: " +
            "after a lost answer or a client timeout, send the same request again. It is synchronous, with no 202 " +
            "and no polling, so the client timeout must cover " +
            "a push of the largest allowed content. Requires the CREATE_REPOSITORIES permission.",
        security = [SecurityRequirement(name = BEARER_AUTH)],
        parameters = [Parameter(name = "sshUrl", `in` = ParameterIn.QUERY, description = SSH_URL_DESCRIPTION, required = true)],
        // Spelled out because the parts are bound with `required = false` (see below), which would list them as optional
        // query parameters; here they are the multipart body they are, with what the server really requires.
        requestBody = io.swagger.v3.oas.annotations.parameters.RequestBody(
            required = true,
            content = [
                Content(
                    mediaType = MediaType.MULTIPART_FORM_DATA_VALUE,
                    schema = Schema(type = "object", requiredProperties = ["marker", "branch"]),
                    schemaProperties = [
                        SchemaProperty(name = "marker", schema = Schema(type = "string", description = MARKER_DESCRIPTION)),
                        SchemaProperty(name = "branch", schema = Schema(type = "string", description = BRANCH_DESCRIPTION)),
                        SchemaProperty(
                            name = "commitMessage",
                            schema = Schema(type = "string", description = COMMIT_MESSAGE_DESCRIPTION),
                        ),
                        SchemaProperty(
                            name = "content",
                            schema = Schema(type = "string", format = "binary", description = CONTENT_DESCRIPTION),
                        ),
                    ],
                ),
            ],
        ),
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "201",
            description = "Created: the repository was created, or got its content, by this call. The state is the one " +
                "the call made, not read back",
            content = [
                Content(
                    schema = Schema(implementation = CreateRepositoryResult::class),
                    examples = [ExampleObject(name = "created", value = CREATED_EXAMPLE)],
                ),
            ],
        ),
        ApiResponse(
            responseCode = "200",
            description = "The repository was already provisioned for this marker; nothing written",
            content = [
                Content(
                    schema = Schema(implementation = CreateRepositoryResult::class),
                    examples = [ExampleObject(name = "already provisioned", value = PROVISIONED_EXAMPLE)],
                ),
            ],
        ),
        ApiResponse(
            responseCode = "400",
            description = "INVALID_REQUEST: the sshUrl is missing, no configured VCS service supports it, or its project or " +
                "organisation is not a plain key or name (several path segments, `.` or `..`, a percent escape, a personal " +
                "project); the marker is " +
                "blank, not a single line of printable characters, padded with whitespace or over 255 characters; the " +
                "branch is missing or not a valid branch name; the project or organisation of the repository does not " +
                "exist. INVALID_CONTENT: the content is not a plain file part, does not open as a zip, holds no files, " +
                "has an entry name or symlink target that is not UTF-8 or holds " +
                "a NUL, has a `.git` path segment (also as Git reads it on NTFS and HFS+), an absolute or escaping " +
                "path, a symlink pointing outside the root (also through other " +
                "symlinks), a path used twice, a directory entry with data, or inflates to more than 10 times the size " +
                "limit or to more than 100,000 entries. The message names the first offending entry",
            content = [Content(schema = Schema(implementation = ErrorResponse::class))],
        ),
        ApiResponse(
            responseCode = "401",
            description = "UNAUTHORIZED: no token, or the token is rejected",
            content = [Content(schema = Schema(implementation = ErrorResponse::class))],
        ),
        ApiResponse(
            responseCode = "403",
            description = "FORBIDDEN: the token lacks the CREATE_REPOSITORIES permission; or TARGET_NOT_ALLOWED: " +
                "the VCS service has no provisioning credential",
            content = [Content(schema = Schema(implementation = ErrorResponse::class))],
        ),
        ApiResponse(
            responseCode = "409",
            description = "REPOSITORY_EXISTS: the repository exists with another description (also found after a rejected push); " +
                "REPOSITORY_CONFLICT: it carries the marker but holds other content, or another default branch, or the " +
                "repository is gone after a rejected push. The body carries repositoryState; " +
                "its rootCommitMarker is null when the root commit has no trailer or the root is unknown, and with " +
                "REPOSITORY_EXISTS also when the default branch history is longer than the 100-page cap",
            content = [
                Content(
                    schema = Schema(implementation = ErrorResponse::class),
                    examples = [ExampleObject(name = "conflict", value = CONFLICT_EXAMPLE)],
                ),
            ],
        ),
        ApiResponse(
            responseCode = "413",
            description = "INVALID_CONTENT: the upload is larger than vcs-facade.provisioning.max-content-size",
            content = [Content(schema = Schema(implementation = ErrorResponse::class))],
        ),
        ApiResponse(
            responseCode = "415",
            description = "OTHER: the request is not multipart/form-data, or has no Content-Type",
            content = [Content(schema = Schema(implementation = ErrorResponse::class))],
        ),
        ApiResponse(
            responseCode = "500",
            description = "OTHER: the VCS could not be read, its create call failed and the repository is still missing " +
                "(the project or organisation exists), the push target could not be determined, or the clone URL the " +
                "VCS reports does not match its configured URL (nothing was sent), or the push failed and the state " +
                "could not be read afterwards (the state is unknown; the caller may repeat)",
            content = [Content(schema = Schema(implementation = ErrorResponse::class))],
        ),
        ApiResponse(
            responseCode = "502",
            description = "REPOSITORY_EMPTY: the repository is there, empty and marked, but the content could not be " +
                "pushed (not the push target lookup, which answers 500). A failed push, refused or lost, is settled by " +
                "reading the state like a rejected one (a lost acknowledgement answers 200); 502 means the repository is " +
                "still empty after the reads; a repeat pushes",
            content = [Content(schema = Schema(implementation = ErrorResponse::class))],
        ),
    )
    @PostMapping("repository", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE], produces = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("@permissionEvaluator.hasPermission('CREATE_REPOSITORIES')")
    fun createRepository(
        // Resolved from the query string by `ProvisioningWebConfig.CreateTargetInterceptor`, before the upload is parsed.
        @RequestAttribute(ProvisioningWebConfig.TARGET_ATTRIBUTE) target: ProvisioningTarget,
        // Optional here so an upload over the limit, whose parts are then unreadable, answers 413 and not 400.
        @Parameter(hidden = true)
        @RequestParam("marker", required = false) marker: String?,
        @Parameter(hidden = true)
        @RequestParam("branch", required = false) branch: String?,
        @Parameter(hidden = true)
        @RequestParam("commitMessage", required = false) commitMessage: String?,
        @Parameter(hidden = true)
        @RequestPart("content", required = false) content: MultipartFile?,
        request: HttpServletRequest,
    ): ResponseEntity<CreateRepositoryResult> {
        val (checkedMarker, checkedBranch) = CreateRequestChecks.validate(marker, branch)
        // A `content` part without a filename is a form field, not a file: no MultipartFile, so it must not pass as "no content".
        if (content == null && request.getParameter("content") != null) {
            throw InvalidContentException("The content must be sent as a file part")
        }
        // The upload is kept in a temporary file, checked and pushed from there, and deleted when the block ends,
        // whatever happens.
        val result = content?.let { uploadedZips.validate(it) }.use { validatedZip ->
            repositoryCreator.create(
                VcsServiceProvisioningProvider(target.service),
                target.group,
                target.repository,
                CreateRequest(checkedMarker, checkedBranch, commitMessage, validatedZip),
            )
        }
        return ResponseEntity.status(if (result.created) HttpStatus.CREATED else HttpStatus.OK).body(result)
    }

    companion object {
        const val BEARER_AUTH = "bearerAuth"
        private const val SSH_URL_DESCRIPTION = "SSH URL of the repository, as configured for a VCS service"
        private const val MARKER_DESCRIPTION =
            "Required, validated by the server (400 INVALID_REQUEST when missing or invalid): non-blank, " +
                "one line of printable characters, no leading or trailing whitespace, at most 255 characters. " +
                "Stored as the repository description and as a trailer of the root commit"
        private const val BRANCH_DESCRIPTION =
            "Required, validated by the server (400 INVALID_REQUEST when missing or invalid): the default " +
                "branch of the repository, which must be a valid Git branch name"
        private const val COMMIT_MESSAGE_DESCRIPTION =
            "The message of the root commit. Defaults to `Initial content` when missing or blank. " +
                "A blank line and the trailer `Provisioning-Marker: <marker>` are appended to it"
        private const val CONTENT_DESCRIPTION =
            "Optional. A zip with the initial files, sent as a file part (a plain form field is rejected). " +
                "400 INVALID_CONTENT unless it opens as a zip and holds at least one file; entry names and symlink " +
                "targets must be UTF-8 without NUL (no legacy code pages); no entry has a `.git` path segment (also as " +
                "Git reads it on NTFS and HFS+); no path is absolute or escapes the root; no symlink points outside " +
                "the root (also through other symlinks); no path " +
                "is used twice or below a file; no directory entry carries data; and it inflates to at most 10 times " +
                "the size limit in at most 100,000 entries. 413 when the upload is over the size limit. Executable " +
                "bits and symlinks are kept"

        private const val CREATED_EXAMPLE = """{"created": true, "state": {"status": "PRESENT", "marker": "my-component", """ +
            """"defaultBranch": "main", "hasCommits": true, "rootCommitMarker": "my-component"}}"""
        private const val PROVISIONED_EXAMPLE = """{"created": false, "state": {"status": "PRESENT", "marker": "my-component", """ +
            """"defaultBranch": "main", "hasCommits": true, "rootCommitMarker": "my-component"}}"""
        private const val CONFLICT_EXAMPLE = """{"errorCode": "REPOSITORY_CONFLICT", "errorMessage": "The repository holds """ +
            """content that does not carry the request's marker", "repositoryState": {"status": "PRESENT", """ +
            """"marker": "my-component", "defaultBranch": "main", "hasCommits": true, "rootCommitMarker": null}}"""

        private val log = LoggerFactory.getLogger(ProvisioningController::class.java)
    }
}
