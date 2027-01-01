#!/usr/bin/env python3
"""Builds a release of the Plurex SDK from its source, and compares the result with what was published.

    git clone --branch <version> https://github.com/Plurex/plurex-sdk.git
    cd plurex-sdk
    python3 scripts/verify_release.py             the plugin jars, the library jars and the gateway's two images
    python3 scripts/verify_release.py --clients   those, and the Python, TypeScript, C# and Rust packages

It needs Python 3.11 or later, JDK 17 and Docker. --clients also needs Node.js, the .NET SDK, Rust and buf, at the
versions that .github/workflows/release.yml names. It signs in to nothing, and uses nothing outside Python's
standard library.

What it says of each file:

    identical       every byte is the same
    same contents   every file inside is the same, and only the packing differs, such as the compression
    DIFFERENT       something inside is not what the source builds. The script lists it, and exits with 1

VERIFYING.md says what this proves and what it does not.
"""

from __future__ import annotations

import argparse
import hashlib
import io
import json
import os
import shutil
import subprocess
import sys
import tarfile
import tempfile
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RELEASES = "https://github.com/Plurex/plurex-sdk/releases/download"
CHECKSUMS = ("md5", "sha1", "sha256", "sha512")
# What NuGet adds to a package when it takes it.
ADDED_BY_NUGET = {".signature.p7s"}
# What an image does when it starts. Its labels are left out: they name the release and its commit.
CONFIG = ("Entrypoint", "Cmd", "Env", "User", "WorkingDir", "Volumes", "ExposedPorts", "Healthcheck", "OnBuild", "Shell")
# The gateway's images are for this platform.
PLATFORM = "linux/amd64"

differences = 0


def say(result: str, name: str, details: list[str] | None = None) -> None:
    global differences
    print(f"{result:<15} {name}", flush=True)
    for line in (details or [])[:20]:
        print(f"{'':<15}   {line}")
    if details and len(details) > 20:
        print(f"{'':<15}   and {len(details) - 20} more")
    if result == "DIFFERENT":
        differences += 1


def run(*command: str, cwd: Path = ROOT, env: dict[str, str] | None = None) -> str:
    """Runs a command and gives what it printed. Shows all of it, and stops, if the command fails."""
    done = subprocess.run(command, cwd=cwd, env={**os.environ, **(env or {})}, capture_output=True, text=True)
    if done.returncode != 0:
        sys.exit(f"{' '.join(command)} failed:\n{done.stdout}{done.stderr}")
    return done.stdout.strip()


def fetch(url: str) -> bytes | None:
    """What is at the address, or None if nothing is."""
    request = urllib.request.Request(url, headers={"User-Agent": "plurex-sdk-verify-release"})
    try:
        with urllib.request.urlopen(request, timeout=60) as answer:
            return answer.read()
    except urllib.error.HTTPError as refused:
        if refused.code in (403, 404):
            return None
        raise


# Files


def entries(archive: bytes) -> dict[str, bytes] | None:
    """The files inside a zip, a jar or a tar.gz, or None for any other file."""
    if zipfile.is_zipfile(io.BytesIO(archive)):
        with zipfile.ZipFile(io.BytesIO(archive)) as opened:
            names = opened.namelist()
            if len(names) != len(set(names)):
                sys.exit("An archive names a file twice, so what it holds depends on who opens it")
            return {name: opened.read(name) for name in names}
    if archive[:2] == b"\x1f\x8b":
        with tarfile.open(fileobj=io.BytesIO(archive), mode="r:gz") as opened:
            members = opened.getmembers()
            if len(members) != len({member.name for member in members}):
                sys.exit("An archive names a file twice, so what it holds depends on who opens it")
            return {
                member.name: opened.extractfile(member).read() if member.isfile() else repr((member.type, member.linkname)).encode()
                for member in members
            }
    return None


def is_own_checksum(name: str, files: dict[str, bytes]) -> bool:
    """Whether a file is the right checksum of the file beside it, in its own archive."""
    subject, _, kind = name.rpartition(".")
    return (
        kind in CHECKSUMS
        and subject in files
        and files[name].decode("ascii", "replace").split()[:1] == [hashlib.new(kind, files[subject]).hexdigest()]
    )


def without_checksums(name: str, files: dict[str, bytes]) -> bytes | None:
    """Gradle's description of a module, `.module`, without the sizes and checksums it gives for the jars beside it.

    None if one of them is wrong for the jar in its own archive, or if the file is no such description.
    """
    if not name.endswith(".module"):
        return None
    described = json.loads(files[name])
    beside = name.rpartition("/")[0]
    for variant in described.get("variants", []):
        for file in variant.get("files", []):
            jar = files.get(f"{beside}/{file['url']}" if beside else file["url"])
            if jar is None or file.pop("size") != len(jar):
                return None
            if any(file.pop(kind) != hashlib.new(kind, jar).hexdigest() for kind in CHECKSUMS):
                return None
    return json.dumps(described).encode()


def differing(built: bytes, published: bytes, ignore: set[str], within: str = "") -> list[str]:
    """What differs between two files, looking inside them when they are archives."""
    if built == published:
        return []
    ours, theirs = entries(built), entries(published)
    if ours is None or theirs is None:
        return [within or "the file itself"]
    found = []
    for name in sorted(ours.keys() | theirs.keys()):
        path = f"{within}!{name}" if within else name
        if name in ignore:
            continue
        if name not in theirs:
            found.append(f"{path} is not in the published file")
        elif name not in ours:
            found.append(f"{path} is only in the published file")
        elif is_own_checksum(name, ours) and is_own_checksum(name, theirs):
            continue
        else:
            here, there = without_checksums(name, ours), without_checksums(name, theirs)
            if here is None or here != there:
                found += differing(ours[name], theirs[name], ignore, path)
    return found


def compare(name: str, built: Path, published: bytes | None, ignore: set[str] = frozenset(), optional: bool = False) -> None:
    if published is None:
        say("not there" if optional else "DIFFERENT", name, None if optional else ["nothing is published under this name"])
        return
    ours = built.read_bytes()
    found = differing(ours, published, set(ignore))
    if found:
        say("DIFFERENT", name, found)
    elif ours == published:
        say("identical", name, [f"sha256 {hashlib.sha256(published).hexdigest()}"])
    else:
        say("same contents", name, [f"sha256 {hashlib.sha256(published).hexdigest()}"])


def only(pattern: str) -> Path:
    found = list(ROOT.glob(pattern))
    if len(found) != 1:
        sys.exit(f"Expected one file at {pattern} and found {len(found)}: start from a fresh clone")
    return found[0]


# Images


def filesystem(image: str) -> dict[str, tuple]:
    """Every file of an image, with what it holds, who owns it and what may be done with it."""
    container = run("docker", "create", "--platform", PLATFORM, image)
    try:
        export = subprocess.Popen(["docker", "export", container], stdout=subprocess.PIPE)
        files = {}
        with tarfile.open(fileobj=export.stdout, mode="r|") as opened:
            for member in opened:
                content = hashlib.sha256(opened.extractfile(member).read()).hexdigest() if member.isfile() else ""
                # Whether a file's group may write to it follows the settings of the machine that built the image.
                mode = member.mode & ~0o020
                files[member.name] = (member.type, mode, member.uid, member.gid, member.linkname, content)
        if export.wait() != 0:
            sys.exit(f"docker export of {image} failed")
        return files
    finally:
        run("docker", "rm", container)


def config(image: str) -> dict:
    held = json.loads(run("docker", "image", "inspect", image))[0]["Config"]
    return {key: held.get(key) or None for key in CONFIG}


def compare_image(built: str, published: str) -> None:
    run("docker", "pull", "--platform", PLATFORM, published)
    ours, theirs = filesystem(built), filesystem(published)
    found = []
    for path in sorted(ours.keys() | theirs.keys()):
        if path not in theirs:
            found.append(f"/{path} is not in the published image")
        elif path not in ours:
            found.append(f"/{path} is only in the published image")
        elif ours[path] != theirs[path]:
            found.append(f"/{path}")
    ours, theirs = config(built), config(published)
    found += [f"{key}: {ours[key]} here, {theirs[key]} published" for key in CONFIG if ours[key] != theirs[key]]
    say("DIFFERENT" if found else "same contents", published, found)


# The release


def jars(version: str, release) -> None:
    run("./gradlew", "--no-build-cache", "assemble", "shadowJar", ":gateway:installDist", ":gateway:installPlugins")
    run("./gradlew", "--no-build-cache", "centralBundle")
    plugins = sorted([*ROOT.glob(f"provider-imp-*/build/libs/*-{version}-plugin.jar"),
                      *ROOT.glob(f"gateway-extension-assets/build/libs/*-{version}-plugin.jar")])
    if not plugins:
        sys.exit("The build made no plugin jar")
    for plugin in plugins:
        compare(plugin.name, plugin, release(plugin.name))
    archive = f"plurex-sdk-maven-{version}.zip"
    compare(archive, only("build/central/central-bundle.zip"), release(archive))


def images(version: str, release) -> None:
    named = release(f"gateway-images-{version}.txt")
    if named is None:
        say("DIFFERENT", f"gateway-images-{version}.txt", ["the release does not name its images"])
        return
    plain, every = f"plurex-verify:{version}", f"plurex-verify:{version}-all"
    try:
        run("docker", "build", "--platform", PLATFORM, "-t", plain, "gateway")
        run("docker", "build", "--platform", PLATFORM, "-t", every, "-f", "gateway/Dockerfile.all",
            "--build-arg", f"GATEWAY_IMAGE={plain}", "gateway")
        for image in named.decode().split():
            compare_image(every if image.partition("@")[0].endswith("-all") else plain, image)
    finally:
        subprocess.run(["docker", "image", "rm", "-f", every, plain], capture_output=True)


def clients(version: str, release) -> None:
    number, _, candidate = version.partition("-rc.")
    python_version = f"{number}rc{candidate}" if candidate else number
    with tempfile.TemporaryDirectory() as made:
        out = Path(made)
        # Each is built from a copy, because a build writes the version into some of them.
        copy = out / "sdk"
        run("git", "clone", "--quiet", "--no-local", "--branch", version, str(ROOT), str(copy))

        run(sys.executable, "-m", "venv", str(out / "venv"))
        python = str(out / "venv" / "bin" / "python")
        run(python, "-m", "pip", "install", "--quiet", "build")
        run(python, "-m", "build", "gateway-client-python", cwd=copy)
        on_pypi = json.loads(fetch(f"https://pypi.org/pypi/plurex/{python_version}/json") or b'{"urls": []}')
        at = {file["filename"]: file["url"] for file in on_pypi["urls"]}
        made_here = {file.name: file for file in (copy / "gateway-client-python/dist").iterdir()}
        for name, file in sorted(made_here.items()):
            compare(name, file, release(name))
            compare(f"{name} on PyPI", file, fetch(at[name]) if name in at else None, optional=True)
        for name in sorted(at.keys() - made_here.keys()):
            say("DIFFERENT", f"{name} on PyPI", ["the source does not build this file"])

        typescript = copy / "gateway-client-typescript"
        run("npm", "ci", cwd=typescript)
        run("npm", "pkg", "set", f"version={version}", cwd=typescript)
        run("npm", "pack", cwd=typescript)
        name = f"plurex-sdk-{version}.tgz"
        compare(name, typescript / name, release(name))
        compare(f"{name} on npm", typescript / name, fetch(f"https://registry.npmjs.org/@plurex/sdk/-/sdk-{version}.tgz"), optional=True)

        run("dotnet", "pack", "gateway-client-csharp/src/Plurex", "-o", str(out / "nuget"), cwd=copy)
        name = f"Plurex.{version}.nupkg"
        compare(name, out / "nuget" / name, release(name))
        compare(f"{name} on NuGet", out / "nuget" / name,
                fetch(f"https://api.nuget.org/v3-flatcontainer/plurex/{version}/plurex.{version}.nupkg"), ADDED_BY_NUGET, optional=True)

        rust = copy / "gateway-client-rust"
        manifest = rust / "Cargo.toml"
        lines = manifest.read_text().split("\n")
        lines[next(i for i, line in enumerate(lines) if line.startswith("version = "))] = f'version = "{version}"'
        manifest.write_text("\n".join(lines))
        run("cargo", "run", "--manifest-path", "generate/Cargo.toml", cwd=rust)
        run("cargo", "package", "--allow-dirty", cwd=rust)
        name = f"plurex-{version}.crate"
        compare(name, rust / "target/package" / name, release(name))
        compare(f"{name} on crates.io", rust / "target/package" / name,
                fetch(f"https://static.crates.io/crates/plurex/{name}"), optional=True)


def main() -> None:
    asked = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    asked.add_argument("version", nargs="?", help="the release, when the commit carries more than one release's tag")
    asked.add_argument("--clients", action="store_true", help="also build and compare the clients' packages")
    asked.add_argument("--files", type=Path, help="a directory that holds the release's files, in place of downloading them")
    options = asked.parse_args()

    tags = [tag for tag in run("git", "tag", "--points-at", "HEAD").split() if tag[0].isdigit()]
    version = options.version or (tags[0] if len(tags) == 1 else None)
    if version not in tags:
        sys.exit(f"This is not the source of a release, or of more than one. The release tags of this commit: {tags}")
    if run("git", "status", "--porcelain", "--untracked-files=no"):
        sys.exit("The source here was changed since the release: start from a fresh clone")
    for tool in ["docker", *(["npm", "dotnet", "cargo", "buf"] if options.clients else [])]:
        if not shutil.which(tool):
            sys.exit(f"{tool} is not installed")
    os.environ["PLUREX_SDK_VERSION"] = version

    def release(name: str) -> bytes | None:
        if options.files:
            held = options.files / name
            return held.read_bytes() if held.exists() else None
        return fetch(f"{RELEASES}/{version}/{name}")

    print(f"Release {version}, commit {run('git', 'rev-parse', 'HEAD')}\n", flush=True)
    jars(version, release)
    images(version, release)
    if options.clients:
        clients(version, release)
    print()
    if differences:
        sys.exit(f"{differences} of these are not what the source builds.")
    print("Everything compared is what the source builds.")


if __name__ == "__main__":
    main()
