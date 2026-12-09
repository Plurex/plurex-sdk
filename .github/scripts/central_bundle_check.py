#!/usr/bin/env python3
"""Checks the archive `./gradlew centralBundle` makes against what Maven Central asks of a release.

    central_bundle_check.py <archive> [--version <version>] [--signed]

Central refuses a release whose modules lack a sources jar, a javadoc jar, a checksum, a signature or
a part of the POM. This reads the archive for the same things before it is uploaded, and on every pull
request, where nothing is signed. `--version` is the one version every module must have, and `--signed`
asks for a signature beside every file. It prints the modules it found, or what is wrong.
"""

from __future__ import annotations

import argparse
import hashlib
import sys
import zipfile
from xml.etree import ElementTree

GROUP = "io.plurex.sdk"
POM = "{http://maven.apache.org/POM/4.0.0}"
CHECKSUMS = (".md5", ".sha1", ".sha256", ".sha512")
REQUIRED_CHECKSUMS = {".md5": hashlib.md5, ".sha1": hashlib.sha1}
# What the POM of a module must say, as paths below <project>.
REQUIRED_IN_POM = (
    "name",
    "description",
    "url",
    "licenses/license/name",
    "licenses/license/url",
    "developers/developer/name",
    "scm/connection",
    "scm/developerConnection",
    "scm/url",
)


def problems_of(archive: zipfile.ZipFile, version: str | None, signed: bool) -> tuple[list[str], list[str]]:
    names = {name for name in archive.namelist() if not name.endswith("/")}
    problems: list[str] = []
    modules: dict[tuple[str, str], set[str]] = {}
    prefix = GROUP.replace(".", "/") + "/"
    for name in sorted(names):
        parts = name.removeprefix(prefix).split("/")
        if not name.startswith(prefix) or len(parts) != 3:
            problems.append(f"{name}: not a file of a module of group {GROUP}")
            continue
        modules.setdefault((parts[0], parts[1]), set()).add(parts[2])

    for (module, found_version), files in sorted(modules.items()):
        where = f"{prefix}{module}/{found_version}/"
        base = f"{module}-{found_version}"
        if version is not None and found_version != version:
            problems.append(f"{module}: its version is {found_version}, not {version}")
        for needed in (".pom", ".jar", "-sources.jar", "-javadoc.jar"):
            if base + needed not in files:
                problems.append(f"{module}: no {base}{needed}")
        for file in sorted(files):
            if file.endswith(CHECKSUMS) or file.endswith(".asc"):
                continue
            content = archive.read(where + file)
            for suffix, digest in REQUIRED_CHECKSUMS.items():
                if file + suffix not in files:
                    problems.append(f"{module}: no {file}{suffix}")
                elif archive.read(where + file + suffix).decode().strip() != digest(content).hexdigest():
                    problems.append(f"{module}: {file}{suffix} is not the checksum of {file}")
            if signed and file + ".asc" not in files:
                problems.append(f"{module}: no signature {file}.asc")
        if base + ".pom" in files:
            problems += [f"{module}: {problem}" for problem in pom_problems(archive.read(where + base + ".pom"), module, found_version)]
    if not modules:
        problems.append("the archive holds no module")
    return [f"{module} {found_version}" for module, found_version in sorted(modules)], problems


def pom_problems(pom: bytes, module: str, version: str) -> list[str]:
    project = ElementTree.fromstring(pom)
    problems = []
    for element, expected in (("groupId", GROUP), ("artifactId", module), ("version", version)):
        if project.findtext(POM + element) != expected:
            problems.append(f"the POM's {element} is not {expected}")
    for path in REQUIRED_IN_POM:
        found = project.findtext("/".join(POM + step for step in path.split("/")))
        if not (found and found.strip()):
            problems.append(f"the POM has no {path}")
    for dependency in project.iter(POM + "dependency"):
        if not dependency.findtext(POM + "version"):
            problems.append(f"the POM's dependency {dependency.findtext(POM + 'artifactId')} has no version")
    return problems


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("archive")
    parser.add_argument("--version")
    parser.add_argument("--signed", action="store_true")
    arguments = parser.parse_args()
    with zipfile.ZipFile(arguments.archive) as archive:
        modules, problems = problems_of(archive, arguments.version, arguments.signed)
    for problem in problems:
        print(problem, file=sys.stderr)
    if problems:
        return 1
    print(f"{len(modules)} modules, {'signed' if arguments.signed else 'not signed'}:")
    for module in modules:
        print(f"  {module}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
