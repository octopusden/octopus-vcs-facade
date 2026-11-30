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
`provisioning` block: a credential (`token`, or `username` and `password`) and `allowed-groups`, the Bitbucket project
keys or Gitea organisations provisioning may touch (compared case-insensitively; empty means nothing is allowed).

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
          allowed-groups:
            - PROJ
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
permission (`401`/`403`), allow-list (`403`), request (`400`), content (`400`/`413`), then the create (`201`/`200`,
`409`, `502`). The permission and the allow-list are settled before the upload is read, so an oversized upload from a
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
| 400    | `INVALID_REQUEST`: the `sshUrl` is missing, or no configured VCS service supports the SSH URL; for the create also a bad `marker` or a missing or invalid `branch`. |
| 400    | `INVALID_CONTENT`: the zip of the create breaks a content rule.                                                             |
| 401    | `UNAUTHORIZED`: no token, or the token is rejected. A configuration problem, do not retry.                                  |
| 403    | `FORBIDDEN`: the token lacks `CREATE_REPOSITORIES`; or `TARGET_NOT_ALLOWED`: the VCS has no provisioning credential or the group is not allowed. |
| 409    | `REPOSITORY_EXISTS`: the repository exists with another description; `REPOSITORY_CONFLICT`: it carries the marker but holds other content or another default branch. The body carries `repositoryState`. |
| 413    | `INVALID_CONTENT`: the upload is larger than `max-content-size`.                                                            |
| 415    | `OTHER`: the create got a body that is not `multipart/form-data`, or no `Content-Type`. Permission is still checked first.   |
| 502    | `REPOSITORY_EMPTY`: the repository is there, empty and marked, but the content could not be pushed; a repeat pushes.        |
| 5xx    | The VCS could not be read. This is never answered as "missing".                                                             |

Paths nothing is mapped to answer `404` with error code `OTHER` (not `NOT_FOUND`, which means a missing repository) and wrong methods `405`, with or without provisioning enabled.
