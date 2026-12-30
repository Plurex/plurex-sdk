#!/usr/bin/env python3
"""Makes the Maven repository served at https://maven.plurex.io from the archives of every release.

    maven_site.py <directory of plurex-sdk-maven-*.zip> <directory to make>

Each archive holds one release's modules, laid out as a Maven repository. They are laid over each other, and each
module is given the index of its versions, which a build reads for a version such as `0.+`. A provider plugin's own
jar, `-plugin.jar`, is left out: it is a file of the GitHub release, for a gateway to load, and no build depends on
it. A page at the root says how the repository is used.

GitHub Pages serves a site of 1 GB at most, so this fails before that, and warns on the way there.
"""

from __future__ import annotations

import argparse
import hashlib
import re
import sys
import zipfile
from pathlib import Path

GROUP = "io/plurex/sdk"
VERSION = re.compile(r"(\d+)\.(\d+)\.(\d+)(?:-rc\.(\d+))?")
CHECKSUMS = {"md5": hashlib.md5, "sha1": hashlib.sha1, "sha256": hashlib.sha256, "sha512": hashlib.sha512}
WARN_BYTES = 700_000_000
MOST_BYTES = 950_000_000

PAGE = """<!doctype html>
<html lang="en">
<meta charset="utf-8">
<meta name="viewport" content="width=device-width">
<title>The Plurex SDK's Maven repository</title>
<h1>The Plurex SDK's Maven repository</h1>
<p>This address holds the jars of the Plurex SDK, in the group <code>io.plurex.sdk</code>. Add it to your build:</p>
<pre>repositories {{
    mavenCentral()
    maven("https://maven.plurex.io")
}}

dependencies {{
    implementation("io.plurex.sdk:gateway-client-kotlin:{latest}")
}}</pre>
<p>The documentation is at <a href="https://docs.plurex.io">docs.plurex.io</a>.</p>
</html>
"""


def order(version: str) -> tuple[int, ...]:
    """A version's place among the others: a pre-release comes before its release."""
    found = VERSION.fullmatch(version)
    if not found:
        raise ValueError(f"{version} is not a version a release has")
    major, minor, patch, candidate = found.groups()
    return int(major), int(minor), int(patch), candidate is None, int(candidate or 0)


def unpack(archive: Path, site: Path) -> None:
    with zipfile.ZipFile(archive) as release:
        for name in release.namelist():
            if name.endswith("/") or "-plugin.jar" in name:
                continue
            parts = name.split("/")
            if not name.startswith(GROUP + "/") or len(parts) != 6 or ".." in parts:
                raise ValueError(f"{archive.name}: {name} is not a file of a module of io.plurex.sdk")
            order(parts[4])
            target = site / name
            if target.exists():
                raise ValueError(f"{archive.name}: {name} is in another release as well")
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(release.read(name))


def write_index(module: Path) -> None:
    versions = sorted((found.name for found in module.iterdir() if found.is_dir()), key=order)
    releases = [version for version in versions if "-" not in version]
    lines = ['<?xml version="1.0" encoding="UTF-8"?>', "<metadata>", "  <groupId>io.plurex.sdk</groupId>"]
    lines += [f"  <artifactId>{module.name}</artifactId>", "  <versioning>", f"    <latest>{versions[-1]}</latest>"]
    if releases:
        lines.append(f"    <release>{releases[-1]}</release>")
    lines += ["    <versions>", *(f"      <version>{version}</version>" for version in versions), "    </versions>"]
    content = "\n".join([*lines, "  </versioning>", "</metadata>", ""]).encode()
    (module / "maven-metadata.xml").write_bytes(content)
    for suffix, digest in CHECKSUMS.items():
        (module / f"maven-metadata.xml.{suffix}").write_text(digest(content).hexdigest())


def make(archives: Path, site: Path) -> list[str]:
    found = sorted(archives.glob("plurex-sdk-maven-*.zip"))
    if not found:
        raise ValueError(f"{archives} holds no archive of a release")
    if site.exists():
        raise ValueError(f"{site} is there already")
    for archive in found:
        unpack(archive, site)
    modules = sorted((site / GROUP).iterdir())
    for module in modules:
        write_index(module)
    versions = sorted({version.name for module in modules for version in module.iterdir() if version.is_dir()}, key=order)
    releases = [version for version in versions if "-" not in version]
    (site / "index.html").write_text(PAGE.format(latest=(releases or versions)[-1]))
    return versions


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("archives", type=Path)
    parser.add_argument("site", type=Path)
    arguments = parser.parse_args()
    try:
        versions = make(arguments.archives, arguments.site)
    except ValueError as problem:
        print(f"::error::{problem}", file=sys.stderr)
        return 1
    size = sum(file.stat().st_size for file in arguments.site.rglob("*") if file.is_file())
    print(f"{len(versions)} versions, {size // 1_000_000} MB: {', '.join(versions)}")
    if size > MOST_BYTES:
        print("::error::GitHub Pages serves 1 GB at most: leave old pre-releases out, or serve the jars elsewhere")
        return 1
    if size > WARN_BYTES:
        print("::warning::The Maven repository is nearing the 1 GB that GitHub Pages serves")
    return 0


if __name__ == "__main__":
    sys.exit(main())
