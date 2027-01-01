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
import gzip
import hashlib
import io
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import urllib.error
import urllib.request
import zipfile
import zlib
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SOURCE = "https://github.com/Plurex/plurex-sdk"
ABOUT = "https://api.github.com/repos/Plurex/plurex-sdk/releases/tags"
MAVEN = "https://maven.plurex.io"
IMAGE = "ghcr.io/plurex/gateway"
CHECKSUMS = ("md5", "sha1", "sha256", "sha512")
# What NuGet adds to a package when it takes it.
ADDED_BY_NUGET = {".signature.p7s"}
# What an image does when it starts. Its labels are left out: they name the release and its commit.
CONFIG = ("Entrypoint", "Cmd", "Env", "User", "WorkingDir", "Volumes", "ExposedPorts", "Healthcheck", "OnBuild", "Shell")
# The gateway's images are for this platform.
PLATFORM = "linux/amd64"

differences = 0
absent = 0


def say(result: str, name: str, details: list[str] | None = None) -> None:
    global differences, absent
    print(f"{result:<15} {name}", flush=True)
    for line in (details or [])[:20]:
        print(f"{'':<15}   {line}")
    if details and len(details) > 20:
        print(f"{'':<15}   and {len(details) - 20} more")
    if result == "DIFFERENT":
        differences += 1
    if result == "not there":
        absent += 1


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


class Unclear(Exception):
    """An archive that one program could read in another way than this one does."""


def zip_entries(archive: bytes) -> dict[str, bytes]:
    with zipfile.ZipFile(io.BytesIO(archive)) as opened:
        files = {}
        at = 0
        for held in sorted(opened.infolist(), key=lambda info: info.header_offset):
            if held.filename in files:
                raise Unclear(f"names {held.filename} twice")
            # Every byte belongs to a file. The sizes of a file may follow it, in 12 to 24 bytes.
            after = held.header_offset - at
            if not (after == 0 or (at > 0 and after in (12, 16, 20, 24) and described)):
                raise Unclear("holds data that is in none of its files")
            described = held.flag_bits & 0x08
            name, extra = (int.from_bytes(archive[held.header_offset + o : held.header_offset + o + 2], "little") for o in (26, 28))
            at = held.header_offset + 30 + name + extra + held.compress_size
            files[held.filename] = opened.read(held)
        after = opened.start_dir - at
        if not (after == 0 or (files and after in (12, 16, 20, 24) and described)) or opened.comment:
            raise Unclear("holds data that is in none of its files")
        return files


def tar_entries(archive: bytes) -> dict[str, bytes]:
    plain = gzip.decompress(archive)
    files = {}
    end = 0
    with tarfile.open(fileobj=io.BytesIO(plain), mode="r:") as opened:
        for member in opened:
            if member.name in files:
                raise Unclear(f"names {member.name} twice")
            content = opened.extractfile(member).read() if member.isfile() else b""
            # What a file is, and who may run it, are part of it.
            files[member.name] = repr((member.type, member.mode, member.linkname)).encode() + b"\n" + content
            end = member.offset_data + (-(-member.size // 512) * 512 if member.isfile() else 0)
    if plain[end:].strip(b"\0"):
        raise Unclear("holds data that is in none of its files")
    return files


def entries(archive: bytes) -> dict[str, bytes] | None:
    """The files inside a zip, a jar or a tar.gz, or None for any other file."""
    try:
        if zipfile.is_zipfile(io.BytesIO(archive)):
            return zip_entries(archive)
        if archive[:2] == b"\x1f\x8b":
            return tar_entries(archive)
    except (zipfile.BadZipFile, tarfile.TarError, EOFError, OSError, zlib.error) as broken:
        raise Unclear(f"cannot be read: {broken}") from broken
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

    def once(pairs: list[tuple[str, object]]) -> dict[str, object]:
        if len(dict(pairs)) != len(pairs):
            raise ValueError("a name is given twice")
        return dict(pairs)

    try:
        described = json.loads(files[name], object_pairs_hook=once)
    except ValueError:
        return None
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
    try:
        ours, theirs = entries(built), entries(published)
    except Unclear as why:
        return [f"{within or 'the file itself'} {why}"]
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
                # Rights that a program has whoever runs it, such as file capabilities.
                rights = tuple(sorted((k, v) for k, v in member.pax_headers.items() if "xattr" in k))
                files[member.name] = (member.type, member.mode, member.uid, member.gid, member.linkname, rights, content)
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
    bundle = only("build/central/central-bundle.zip")
    compare(archive, bundle, release(archive))
    maven_site(version, entries(bundle.read_bytes()))


def maven_site(version: str, built: dict[str, bytes]) -> None:
    """Compares what maven.plurex.io serves. It leaves out the plugin jars, which no build depends on."""
    names = [name for name in built if not name.endswith("/") and "-plugin.jar" not in name]
    with ThreadPoolExecutor(8) as several:
        served = dict(zip(names, several.map(lambda name: fetch(f"{MAVEN}/{name}"), names)))
    if not any(served.values()):
        say("not there", f"{version} at maven.plurex.io")
        return
    found, packed = [], False
    site = {**built, **{name: content for name, content in served.items() if content is not None}}
    for name in names:
        if served[name] is None:
            found.append(f"{name} is not there")
        elif served[name] != built[name]:
            packed = True
            here, there = without_checksums(name, built), without_checksums(name, site)
            checksums = is_own_checksum(name, built) and is_own_checksum(name, site)
            if not checksums and (here is None or here != there):
                found += differing(built[name], served[name], set(), name)
    say("DIFFERENT" if found else "same contents" if packed else "identical", f"{version} at maven.plurex.io, {len(names)} files", found)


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
        found = re.fullmatch(
            rf"{re.escape(IMAGE)}:{re.escape(version)}@(sha256:[0-9a-f]{{64}})\n"
            rf"{re.escape(IMAGE)}:{re.escape(version)}-all@(sha256:[0-9a-f]{{64}})\n",
            named.decode(),
        )
        if not found:
            say("DIFFERENT", f"gateway-images-{version}.txt", ["it does not name the two images, each by its digest"])
            return
        for name, tag, digest in ((plain, version, found[1]), (every, f"{version}-all", found[2])):
            compare_image(name, f"{IMAGE}@{digest}")
            # The tag is what most people pull. It can be moved, so this is how it stands now.
            tagged = run("docker", "buildx", "imagetools", "inspect", f"{IMAGE}:{tag}", "--format", "{{json .Manifest.Digest}}")
            if tagged.strip('"') != digest:
                say("DIFFERENT", f"{IMAGE}:{tag}", [f"the tag is now {tagged}, and the release named {digest}"])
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
        # The C# assembly records where its source is.
        run("git", "remote", "set-url", "origin", SOURCE, cwd=copy)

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


def attached(version: str) -> None:
    """Checks that the GitHub release holds no file but those this script, or the guide, accounts for."""
    about = fetch(f"{ABOUT}/{version}")
    if about is None:
        print("GitHub did not list the files of the release, so a file too many would not be noticed here.")
        return
    number, _, candidate = version.partition("-rc.")
    python_version = f"{number}rc{candidate}" if candidate else number
    plugins = [f"plurex-{path.name}-{version}-plugin.jar" for path in [*ROOT.glob("provider-imp-*"), ROOT / "gateway-extension-assets"]]
    known = {
        *plugins,
        f"plurex-sdk-maven-{version}.zip",
        f"gateway-images-{version}.txt",
        f"plurex-{python_version}.tar.gz",
        f"plurex-{python_version}-py3-none-any.whl",
        f"plurex-sdk-{version}.tgz",
        f"Plurex.{version}.nupkg",
        f"plurex-{version}.crate",
    }
    known |= {f"{name}.sha256" for name in known} | {f"plurex-sdk-{version}.sigstore.json"}
    extra = sorted({asset["name"] for asset in json.loads(about)["assets"]} - known)
    if extra:
        say("DIFFERENT", f"the GitHub release {version}", [f"{name} is a file too many" for name in extra])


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
        return fetch(f"{SOURCE}/releases/download/{version}/{name}")

    print(f"Release {version}, commit {run('git', 'rev-parse', 'HEAD')}\n", flush=True)
    if not options.files:
        attached(version)
    jars(version, release)
    images(version, release)
    if options.clients:
        clients(version, release)
    print()
    if differences:
        sys.exit(f"{differences} of these are not what the source builds.")
    print("Everything compared is what the source builds.")
    if absent:
        print(f"{absent} were not there to compare. A registry can take an hour to offer a new version: try again later.")


if __name__ == "__main__":
    main()
