# Publishing

How a maintainer makes a release. [VERIFYING.md](VERIFYING.md) says how users check one.

## Make a release

1. Update the digest of the base image in [`gateway/Dockerfile`](gateway/Dockerfile) to the one that this shows:
   `docker buildx imagetools inspect eclipse-temurin:17-jre-alpine`.
2. Put the new version in [`README.md`](README.md), [`compose.yaml`](compose.yaml) and [`VERIFYING.md`](VERIFYING.md).
3. Merge that to `main`.
4. Run the workflow [Release](.github/workflows/release.yml) on `main`, and approve it. Choose `minor` if the release
   can break a program, a plugin or a setting, and `patch` if it cannot.
5. Check the result of its job `verify`, which builds the release again and compares it. If anything differs, find out
   why before telling anyone to use the release.
6. NuGet can take an hour to list a version. When it does, run
   [Verify a release](.github/workflows/verify-release.yml) to check that copy too.

To try a release first, tick `prerelease`. That makes a version such as `0.13.0-rc.1`, which nobody gets by default.

## If a run fails

A version can be published only once.

- **Before the tag was pushed:** run the workflow again with the same choice. It makes the same version.
- **After the tag, and before the GitHub release:** that version is used up. Change the version that `README.md`,
  `compose.yaml` and `VERIFYING.md` name to the next patch version, then run the workflow with `patch`.
- **After the GitHub release:** publish the missing packages by hand from the files kept with the run, or make
  the next release.

## Where it is published

The GitHub release holds every file but the gateway's images, which are only at `ghcr.io`. Each other place has a
switch, which is a variable of the GitHub environment `release`:

| Variable | Where |
|---|---|
| `PUBLISH_GHCR` | the gateway's images, at `ghcr.io/plurex/gateway` |
| `PUBLISH_MAVEN_SITE` | the jars, at `maven.plurex.io` |
| `PUBLISH_PYPI` | the Python client |
| `PUBLISH_NPM` | the TypeScript client |
| `PUBLISH_NUGET` | the C# client |
| `PUBLISH_CRATE` | the Rust client |
| `PUBLISH_MAVEN_CENTRAL` | the jars, at Maven Central. Not in use |

Go reads its client from the repository, by the tag `gateway-client-go/v<version>`.

## What must stay true

Users rely on these to check a release:

- **The same source makes the same files.** Archives hold no dates, and the workflow fixes the version of every tool.
- **Everything published has an attestation**, and was built in the run that published it.
- **A release cannot be changed**, and a tag cannot be moved or deleted. Both are settings of the repository.
- **No stored key can publish.** The registries accept only the release workflow, which a person must approve.
