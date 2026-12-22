# VCS Facade

## Properties

| Name                           | Description                                                               | Mandatory |
|--------------------------------|---------------------------------------------------------------------------|-----------|
| test.platform                  | Test platform. Possible values are: `docker`, `okd`.                      | **+**     |
| test.profile                   | Test profile. Possible values are: `bitbucket`, `gitea` .                 | **+**     |
| docker.registry                | Docker registry where 3rd-party base images will be pulled from.          | **+**     |
| octopus.github.docker.registry | Docker registry with octopus images.                                      | **+**     |
| okd.project                    | OKD project (OpenShift namespace). Mandatory if `test.platform` is `okd`. |           |
| okd.cluster-domain             | OKD cluster domain. Mandatory if `test.platform` is `okd`.                |           |
| okd.web-console-url            | URL of OKD web-console. Used to provide links to OKD pods.                |           |
| bitbucket.license              | BitBucket DEV licence. Mandatory if `test.profile` is `bitbucket`.        |           |

## Build prerequisites

* **java** JDK 21
* **docker** with login performed
* standalone **docker-compose** if `test.platform` is `docker`
* **oc** (OpenShift CLI) with login performed if `test.platform` is `okd`

## Build features

Project version is used as docker image tag and **project-unique identifier** of test environment if `test.platform` is `okd`. By default, it is generated using host name and must be overriden via -Pversion=... on CI/CD.   

## Repository provisioning

Two read endpoints for the component provisioning service, which checks a repository's group and reads its state
before provisioning it, and a create endpoint. The create runs every check on its request and its zip, then creates
the repository and pushes the content. Off by default: nothing below exists, and no authentication is wired, until
`vcs-facade.provisioning.enabled` is `true`. Existing endpoints stay public either way.

### Configuration

With provisioning enabled the service validates bearer tokens against an auth server and **must reach it at startup**
(it reads the OpenID configuration then, and fails to start otherwise). Callers need the `CREATE_REPOSITORIES`
permission, which is mapped from the roles of the user via `octopus-security.roles`. Each VCS service gets a
`provisioning` block: a credential (`token`, or `username` and `password`). A VCS service without one is not
provisioned: every call for it answers `403 TARGET_NOT_ALLOWED`. There is no list of allowed projects or organisations;
what the credential may reach is decided by its rights on the VCS, so give the account only the rights it needs.
A leftover `allowed-groups` key in the block is ignored.

```yaml
vcs-facade:
  provisioning:
    enabled: true
    max-content-size: 50MB   # the default
    commit-author:           # required when enabled: the author of the commits the create writes
      name: Provisioner
      email: provisioner@example.org
  vcs:
    services:
      - id: bitbucket
        type: BITBUCKET
        # ... the usual settings of the service
        provisioning:
          token: ${PROVISIONING_TOKEN}   # or username and password
auth-server:
  url: https://auth.example.com
  realm: my-realm
octopus-security:
  roles:
    ROLE_PROVISIONER:
      - CREATE_REPOSITORIES
```

`commit-author.name` and `commit-author.email` must both be set (not blank) when provisioning is enabled, or the service
fails to start.

`max-content-size` caps the zip upload of the create: a larger upload answers `413`. Uploads are limited this way,
and parsed when the handler reads them, only while provisioning is enabled; otherwise Spring's own
`spring.servlet.multipart.*` settings apply. While provisioning is enabled the server also reads and discards up to
twice that much of a body it has already rejected, so the client sees the answer; an upload far above that may get
the connection closed instead. A larger `server.tomcat.max-swallow-size` (or a negative one, meaning unlimited) is kept;
a smaller one is raised to that amount. The upload is stored in a temporary file (`vcs-facade.provisioning.temp-dir`, default
`java.io.tmpdir`) while it is checked and is deleted afterwards, whatever the outcome. A configured `temp-dir` must be an
existing, writable directory, or the service does not start.

### Endpoints

All take the repository SSH URL as the `sshUrl` query parameter and a bearer token.

| Endpoint                                          | Answer                                                                                                                                                                                       |
|---------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `GET /rest/api/2/groups?sshUrl=`                  | `200 {"exists": true\|false}`: whether the project or organisation exists.                                                                                                                   |
| `GET /rest/api/2/repository/state?sshUrl=`        | `200 {"status": "MISSING"\|"PRESENT", "marker", "defaultBranch", "hasCommits", "rootCommitMarker"}`. `marker` is the repository description, `rootCommitMarker` the `Provisioning-Marker` trailer of the root commit (`null` when absent). |
| `POST /rest/api/2/repository?sshUrl=`             | `multipart/form-data` with `marker`, `branch`, an optional `commitMessage` and an optional `content`, a zip sent as a file part. Creates the repository and pushes the content, after the checks below. |

A missing group or repository is a normal `200` answer of the reads.

The create runs these checks in order and stops at the first failure:
permission (`401`/`403`), target (`400` for a malformed project or organisation, `403` for a service without a credential), request (`400`), content (`400`/`413`), then the create (`201`/`200`,
`409`, `502`). The permission and the target are settled before the upload is read, so an oversized upload from a
caller who may not use the endpoint answers `403`, not `413`.

The request rules: the `marker` is not blank, is a single line of printable characters (no control or line-separator
characters), has no leading or trailing whitespace and is at most 255 characters, and the `branch` is given and is a
valid Git branch name; otherwise `400 INVALID_REQUEST`. Without a `content` part there are no content checks.

The content rules: `content` is a file part (a plain form field is rejected) and opens as a zip, no entry has a `.git`
path segment at any depth (including what Git treats as `.git` on NTFS and HFS+, such as `.git.`, `git~1` or
`.git::$INDEX_ALLOCATION`, and a symlink named like `.gitmodules`, `.gitattributes`, `.gitignore` or `.mailmap`), entry names and symlink targets are UTF-8 without NUL (a zip with names in a legacy code page
such as CP437 or CP866 is rejected, since the code page can't be told from the bytes), no path is absolute or escapes the root, no symlink points outside the root (also through
other symlinks of the zip, which are followed with names matched ignoring case, Unicode normalization and HFS+ ignorable characters, as a Windows or macOS checkout reads them; a link through names that such a checkout cannot tell apart, like `d/` and `D/`, is rejected), no entry name or symlink target has a run of more than 30 combining characters or a path segment longer than 255 bytes, no path is used twice (or below a file), a directory entry carries no data, the zip holds at least one file, and it inflates to
at most 10 times `max-content-size` in at most 100,000 entries; otherwise `400 INVALID_CONTENT` naming the first
offending entry (symlink chains are checked after every entry is read). Executable bits and symlinks inside the root are kept. A larger upload answers `413 INVALID_CONTENT`.

Errors:

| Status | Cause                                                                                                                       |
|--------|-----------------------------------------------------------------------------------------------------------------------------|
| 400    | `INVALID_REQUEST`: the `sshUrl` is missing, no configured VCS service supports the SSH URL, or its project or organisation is not a plain key or name (it must match `[a-z0-9][a-z0-9._-]*` after lowercasing: no several path segments, `.` or `..`, percent escapes, or Bitbucket personal projects such as `~user`); for the create also a bad `marker`, a missing or invalid `branch`, or a project or organisation that does not exist. |
| 400    | `INVALID_CONTENT`: the zip of the create breaks a content rule.                                                             |
| 401    | `UNAUTHORIZED`: no token, or the token is rejected. A configuration problem, do not retry.                                  |
| 403    | `FORBIDDEN`: the token lacks `CREATE_REPOSITORIES`; or `TARGET_NOT_ALLOWED`: the VCS service has no provisioning credential. |
| 409    | `REPOSITORY_EXISTS`: the repository exists with another description; `REPOSITORY_CONFLICT`: it carries the marker but holds other content or another default branch. The body carries `repositoryState`; its `rootCommitMarker` is `null` when the root commit has no trailer or the root is unknown, and with `REPOSITORY_EXISTS` also when the default branch history is longer than the 100-page cap. |
| 413    | `INVALID_CONTENT`: the upload is larger than `max-content-size`.                                                            |
| 415    | `OTHER`: the create got a body that is not `multipart/form-data`, or no `Content-Type`. Permission is still checked first.   |
| 502    | `REPOSITORY_EMPTY`: the repository is there, empty and marked, but the content could not be pushed or the push was refused, and it is still empty after the state was read again; a repeat pushes. Not for a failed push target lookup, which is `500`. |
| 5xx    | The VCS could not be read, the create call of the VCS failed, the push target could not be determined, or the clone URL does not match `http-url`; also a default branch history longer than 100 pages of the provider's page size, which the root commit walk does not follow (error code `OTHER`). This is never answered as "missing". |

Paths nothing is mapped to answer `404` with error code `OTHER` (not `NOT_FOUND`, which means a missing repository) and wrong methods `405`, with or without provisioning enabled.

### Create

The create reads the repository first and decides from what is there. Two terms:

* **Our marker**: the repository description equals the `marker` of the request exactly.
* **First commit's marker**: the value of the `Provisioning-Marker: <marker>` line at the end of the message of the
  first commit (the one with no parent) of the default branch, reported as `rootCommitMarker`. A create writes this
  line, so it tells content a create with this marker pushed from content pushed by anyone else.

| What is there                                                    | Request has content | Result                                                                                                |
|------------------------------------------------------------------|---------------------|-------------------------------------------------------------------------------------------------------|
| Missing                                                          | –                   | Create with description = marker and default branch = `branch` in one call; push when content: `201`. |
| Our marker, no commits, default branch reported and not `branch` | –                   | `409 REPOSITORY_CONFLICT`, nothing written.                                                           |
| Our marker, no commits                                           | yes                 | Push: `201`.                                                                                          |
| Our marker, no commits                                           | no                  | `200`.                                                                                                |
| Our marker, commits, first commit's marker is ours               | –                   | `200`.                                                                                                |
| Our marker, commits                                              | no                  | `200`.                                                                                                |
| Our marker, commits, first commit's marker missing or another    | yes                 | `409 REPOSITORY_CONFLICT`.                                                                            |
| Any other description                                            | –                   | `409 REPOSITORY_EXISTS`.                                                                              |

Bitbucket can't report the default branch of an empty repository. It then counts as unknown and the create goes on.
Every `409` body carries `repositoryState`, the state the decision was made from. Its `rootCommitMarker` is `null`
when the root commit has no trailer or the root is unknown, and for `REPOSITORY_EXISTS` also when the default branch
history is longer than the 100-page cap.

Two behaviours are intended:

* The first commit's marker is the only thing compared with the request. A repeat with the same marker but other
  content answers `200` without pushing.
* The default branch is compared only while the repository is empty. With commits, the create answers from the marker
  alone.

#### What a create writes

* The repository, with its description and default branch set in the create call: `defaultBranch` on Bitbucket,
  `default_branch` on Gitea.
* With content, exactly one commit with no parent on `branch`. Author and committer are `commit-author`. The message is
  the `commitMessage` (default `Initial content`), a blank line, and `Provisioning-Marker: <marker>`. File modes are
  kept: `100644`, `100755` and `120000` (symlinks).
* The commit is built without a working tree and pushed create-only to the clone URL the provider reports. The push
  uses the provisioning credential: basic auth for a user name and password, a Bitbucket token as a Bearer token, a
  Gitea token as the basic-auth password.
* The push does not follow HTTP redirects: a redirect fails the push, so the credential and the content go only to the
  clone URL. That URL must also have the scheme, host and port of the VCS service's configured `http-url` (the default
  port of the scheme, 80 or 443, counts as no port); otherwise nothing is sent and the answer is `500`.

Nothing is forced, overwritten or deleted, in any path.

#### Safe to repeat

If the answer is lost or the client times out, send the same request again.

* `502 REPOSITORY_EMPTY`: the repository stays empty and marked, as the reads after a failed push showed. A repeat
  pushes. Only a failed push answers `502`:
  a failure to look up the push target, or a clone URL that does not match `http-url`, answers `500`, since a repeat
  would not fix it.
* A failed create call is followed by one read. If the repository is there now, the table above decides. If it is
  still missing, the VCS is asked whether the project or organisation exists: if not, the answer is
  `400 INVALID_REQUEST`; otherwise `500`, with the failed call as the cause. A provider's "not found" never answers
  `404`.
* A failed push, rejected (the branch was taken in the meantime) or lost on the way, reads the state again, up to 6
  times 500 ms apart while the repository looks empty, and answers by what it finds, writing nothing more. A push
  whose acknowledgement was lost, but whose commit is there, therefore answers `200`. If the reads fail too, the state is
  unknown and the answer is `500` (the push may have landed; a repeat is safe), with the push failure as its cause. `502`
  only when the reads show the repository still ours and empty:

  | State after the reads                                          | Result                      |
  |----------------------------------------------------------------|-----------------------------|
  | Our marker, first commit's marker is ours                      | `200`                       |
  | Our marker, still no commits                                   | `502 REPOSITORY_EMPTY`      |
  | Another description                                            | `409 REPOSITORY_EXISTS`     |
  | Missing                                                        | `409 REPOSITORY_CONFLICT`   |
  | Our marker, commits without our first commit's marker          | `409 REPOSITORY_CONFLICT`   |

  Two identical creates at the same moment end the same way: one answers `201`, the other `200`.
* A `201` answers with the state the push made. It is not read back, because Gitea may report the repository as empty
  for about a second after a push.

#### Synchronous

Unlike the other endpoints there is no `202` and no polling. Set the client timeout to cover a push of
`max-content-size`. The Java client has its own read timeout for the create (`getCreateTimeoutInMillis`, 10 minutes by
default) and never retries it: a retry would upload the content again while the first push may still run.

#### Bodies

Created (`201`; the same shape with `"created": false` for `200`):

```json
{
  "created": true,
  "state": {
    "status": "PRESENT",
    "marker": "my-component",
    "defaultBranch": "main",
    "hasCommits": true,
    "rootCommitMarker": "my-component"
  }
}
```

Conflict (`409`):

```json
{
  "errorCode": "REPOSITORY_CONFLICT",
  "errorMessage": "The repository holds content that does not carry the request's marker",
  "repositoryState": {
    "status": "PRESENT",
    "marker": "my-component",
    "defaultBranch": "main",
    "hasCommits": true,
    "rootCommitMarker": null
  }
}
```

The fixed messages of the `409` and `502` answers (the `502` message also covers a push that failed or was refused while
the repository stayed empty):

| Code                  | Message                                                                                         |
|-----------------------|-------------------------------------------------------------------------------------------------|
| `REPOSITORY_EXISTS`   | The repository exists and does not carry the request's marker                                   |
| `REPOSITORY_CONFLICT` | The push was rejected and the repository is no longer there                                     |
| `REPOSITORY_CONFLICT` | The push failed and the repository is no longer there                                           |
| `REPOSITORY_CONFLICT` | The repository's default branch is not the requested branch                                     |
| `REPOSITORY_CONFLICT` | The repository holds content that does not carry the request's marker                           |
| `REPOSITORY_CONFLICT` | The push was rejected and the repository holds content that does not carry the request's marker |
| `REPOSITORY_CONFLICT` | The push failed and the repository holds content that does not carry the request's marker       |
| `REPOSITORY_EMPTY`    | The repository is there, empty and marked, but its content could not be pushed                  |

### Deployment checklist

| What                                                                           | Where                                            | Notes                                                                                                                                   |
|--------------------------------------------------------------------------------|--------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------|
| `vcs-facade.provisioning.enabled: true`                                        | service config                                   | Off by default.                                                                                                                         |
| `vcs-facade.provisioning.commit-author.name` / `.email`                        | service config                                   | Required when enabled, or the service does not start.                                                                                   |
| `vcs-facade.provisioning.max-content-size`                                     | service config                                   | Optional, default `50MB`.                                                                                                               |
| `vcs-facade.vcs.services[].provisioning.token`, or `.username` and `.password` | secret store (vault), referenced from the config | Per VCS service. Without it every call for that service answers `403 TARGET_NOT_ALLOWED`.                                               |
| `auth-server.url`, `auth-server.realm`                                         | service config                                   | Reached at startup.                                                                                                                     |
| `octopus-security.roles.<ROLE>: [CREATE_REPOSITORIES]`                         | service config                                   | Which callers may provision.                                                                                                            |
| Permissions of the provisioning credential                                     | VCS administration                               | See "Credential permissions" below.                                                                                                     |
| Network                                                                        | infrastructure                                   | vcs-facade reaches the provider's base URL (Bitbucket base URL, Gitea `ROOT_URL`): the push goes to the clone URL the provider reports, which must have the scheme, host and port of the service's `http-url`, else the create answers `500`. |
| Temporary disk                                                                 | infrastructure                                   | The upload (up to `max-content-size`) in `temp-dir`, and the commit being built (up to 10 × `max-content-size`) in `java.io.tmpdir`, per running create; both removed afterwards. |

The rights of the provisioning account are now the main limit on which projects and organisations provisioning can
reach. Give it only the rights below on the projects or organisations that need provisioning, not system or global
admin.

Credential permissions, per project or organisation (from the Bitbucket Data Center and Gitea docs; the points
marked "to verify" are not stated there and are not exercised by the functional tests, which use a username and
password):

- Bitbucket: the account needs project Admin or the project "Create repository" permission (project Write is not
  enough). A project HTTP access token needs Project admin; the push sends a token as `Authorization: Bearer`, which
  the docs describe for clones (to verify for pushes).
- Gitea: the account is in the organisation's owner team, or in a team allowed to create repositories. A token needs
  `write:organization` for the create call and `write:repository` for the push (to verify); the push sends it as the
  basic-auth password with the user name `x-access-token` (to verify).
