# Publishing

How a release of the SDK is made, and what keeps it checkable. [VERIFYING.md](VERIFYING.md) covers the same subject for
the people who use a release.

- [Make a release](#make-a-release)
- [What is published](#what-is-published)
- [What lets users check a release](#what-lets-users-check-a-release)
- [Try a release](#try-a-release)
- [A version is published once](#a-version-is-published-once)

## Make a release

1. Update the gateway's base image. In [`gateway/Dockerfile`](gateway/Dockerfile), put the digest that
   `docker buildx imagetools inspect eclipse-temurin:17-jre-alpine` shows, so that the release has the latest fixes of
   Java and Alpine.
2. Put the new version in [`README.md`](README.md) and [`compose.yaml`](compose.yaml), which name the release a reader
   should run, and in [`VERIFYING.md`](VERIFYING.md).
3. Merge that, run the workflow Release, and approve the run: the environment `release` waits for an approval.
4. Look at the result of the job `verify`, which builds the release again and compares it. If it finds a difference,
   find out why before telling anyone to use the release.
5. When NuGet lists the version, which can take an hour, run the workflow
   [Verify a release](.github/workflows/verify-release.yml) by hand, so that its copy is compared too.

The workflow Release is run by hand on `main`, with a choice of patch, minor or major. It builds everything at the next
version and makes an attestation for each file. Then it pushes the tag, pushes the images and creates the GitHub
release. After that, it publishes to PyPI, NuGet, npm and crates.io.

- If a run fails after the tag and before the GitHub release, its version is used up. Run the workflow again and it
  makes the version after it. Choose `patch` in that case, unless you want to skip a minor or a major version.
- If a run fails after the GitHub release, the version is released, but the places that come after it do not have it.
  Publish it there by hand, from the packages kept with the run, or make the next release.

Choose `minor` for a change that can break a program, a provider plugin or a setting, and `patch` for any other.
[Versions](README.md#versions) says what we tell users.

## What is published

Every release publishes these:

- Every module except the gateway, as a jar in group `io.plurex.sdk`, to a Maven repository that only Plurex can read.
  Each jar comes with its sources, and with its test fixtures if it has any. It also comes with a javadoc jar, which
  holds only a note that says where the documentation is. A provider plugin, and the asset catalogue's plugin, also has
  a plugin jar, `-plugin.jar`.
- The gateway, as the container image `gateway`, to a registry that only Plurex can read. The image has two tags.
  `<version>` holds no plugin. `<version>-all` holds the provider plugins for Binance, Bybit, VALR and paper trading,
  and the asset catalogue's plugin.
- The Go client, as the module `github.com/plurex/plurex-sdk/gateway-client-go`. A second tag on the same commit,
  `gateway-client-go/v<version>`, publishes it.
- The GitHub release, which holds these files, each with its SHA-256 checksum:

  | File | What it is |
  |---|---|
  | `*-<version>-plugin.jar` | the plugin jar of each provider plugin and of the asset catalogue's plugin |
  | `plurex-sdk-maven-<version>.zip` | the jars, laid out as a Maven repository |
  | `plurex-<version>.tar.gz`, `plurex-<version>-py3-none-any.whl` | the Python client |
  | `plurex-sdk-<version>.tgz` | the TypeScript client |
  | `Plurex.<version>.nupkg` | the C# client |
  | `plurex-<version>.crate` | the Rust client |
  | `gateway-images-<version>.txt` | the images at `ghcr.io`, by digest, when the release publishes there |
  | `plurex-sdk-<version>.sigstore.json` | the attestations of the files above, except the list of images: each image has its own |

A release can also publish to seven public places. Each place has a switch, which is a variable of the GitHub
environment `release`. A release publishes to a place only when its variable is set to `true`.

| Variable | What is published | Where |
|---|---|---|
| `PUBLISH_GHCR` | the gateway's image, under both tags | `ghcr.io/plurex/gateway` |
| `PUBLISH_MAVEN_SITE` | the jars, without the plugin jars | the Maven repository `https://maven.plurex.io`, in group `io.plurex.sdk` |
| `PUBLISH_MAVEN_CENTRAL` | the same jars, signed. This switch is not in use | Maven Central, in group `io.plurex.sdk` |
| `PUBLISH_PYPI` | the Python client, as the package `plurex` | PyPI |
| `PUBLISH_NUGET` | the C# client, as the package `Plurex` | NuGet, by the account that the variable `NUGET_USER` names |
| `PUBLISH_NPM` | the TypeScript client, as the package `@plurex/sdk` | npm |
| `PUBLISH_CRATE` | the Rust client, as the crate `plurex` | crates.io |

`https://maven.plurex.io` is a GitHub Pages site. The workflow Maven site makes all of it again from the archives that
the GitHub releases hold. A release starts it, and it can be run by hand if it failed.

The summary of a run says which switches were on and lists what the run published. The clients' packages are also kept
with the run, as the artifacts `python-package`, `csharp-package`, `typescript-package` and `rust-crate`.

## What lets users check a release

Users are told that they can check each of these, so a change must keep them true:

- **The source makes the same files.** [`build.gradle.kts`](build.gradle.kts) leaves dates and the order of files out of
  every archive, [`gateway/Dockerfile`](gateway/Dockerfile) names its base image by digest, and the workflow names the
  exact version of each tool that changes what is made. The workflow
  [Verify a release](.github/workflows/verify-release.yml) runs [`scripts/verify_release.py`](scripts/verify_release.py)
  after each release, on another machine.
- **Every file and image has an attestation**, made in the run that built it. Nothing is published that was built
  anywhere else.
- **A GitHub release is immutable**: a setting of the repository. Its files cannot be changed or added to, so a release
  that is missing a file stays as it is, and the next version replaces it.
- **A tag cannot be moved or deleted**: the ruleset "tags are permanent", which nobody can bypass.
- **No stored key can publish.** Each registry accepts the workflow itself, and only when it runs in the environment
  `release`. That environment runs only from `main` and waits for an approval. Each action that the workflows use is
  pinned to a commit.

## Try a release

To try a release without using up its version, tick `prerelease` when you start the workflow. The version is then the
next version followed by `-rc.` and a number that counts up from 1, such as `0.12.0-rc.1`. The Python package writes the
same version as `0.12.0rc1`. A pre-release is published to the same places as a release, by the same switches. Its
GitHub release is marked as a pre-release and is not shown as the latest. On npm it has the tag `next`, so `npm install
@plurex/sdk` does not install it.

## A version is published once

A version can be published only once. Maven Central, PyPI, NuGet, npm and crates.io keep a version for good, so a
release publishes to them last. When its switch is on, Maven Central checks the jars before anything is published
anywhere. If it refuses them, the release publishes nothing.

`./gradlew publishToMavenLocal` puts the jars in your local Maven repository, at a version that no release can have.
