"""What the build of the package does beyond copying files: its version, and the generated code."""

from __future__ import annotations

import os
import re
import shutil
import subprocess
import tempfile
from email.parser import Parser
from importlib import resources
from pathlib import Path

from hatchling.builders.hooks.plugin.interface import BuildHookInterface
from hatchling.metadata.plugin.interface import MetadataHookInterface

# The packages protoc writes, under src/plurex. Each is generated whole and holds nothing else.
GENERATED = ("assets", "common", "execution", "paper", "_buf")

# The repository's licence and its notice, which the package carries.
LICENCE_FILES = ("LICENSE", "NOTICE")

# The module the rules' own file is generated as. protoc names it buf.validate.validate_pb2, which
# is not this package's to install, so it is kept inside plurex and the imports of it are rewritten.
RULES_MODULE = "from buf.validate import validate_pb2"
RULES_MODULE_HERE = "from plurex._buf.validate import validate_pb2"


class FromTheRepository(MetadataHookInterface):
    """What the package takes from the repository it is in: the SDK's version, and its licence.

    The version is the one the Gradle build reads, written as Python writes a version. The Release
    workflow says it, as PLUREX_SDK_VERSION, because a commit can carry more than one tag. Any
    other build reads it from git: a release's commit carries the tag `<major>.<minor>.<patch>`, or
    `<major>.<minor>.<patch>-rc.<n>` for a pre-release. Any other commit builds a version no
    release can have: it has a local part, which PyPI does not accept.

    The licence and its notice are the repository's own files, copied in beside pyproject.toml so
    that the package carries them. The copies are not committed.
    """

    def update(self, metadata: dict) -> None:
        root = Path(self.root)
        # An sdist says its own version and holds the licence: the repository is not there to read.
        built = root / "PKG-INFO"
        if built.is_file():
            metadata["version"] = Parser().parsestr(built.read_text(encoding="utf-8"))["Version"]
            return
        for name in LICENCE_FILES:
            shutil.copyfile(root.parent / name, root / name)
        described = (
            os.environ.get("PLUREX_SDK_VERSION", "").strip()
            or subprocess.run(
                ["git", "describe", "--tags", "--always", "--dirty", "--match", "[0-9]*"],
                cwd=root,
                check=True,
                capture_output=True,
                text=True,
            ).stdout.strip()
        )
        metadata["version"] = python_version(described)


def python_version(described: str) -> str:
    """`git describe`'s words as a version: `0.4.0-5-g6bcf489-dirty` is `0.4.0+5.g6bcf489.dirty`.

    A pre-release's tag `0.6.0-rc.1` is `0.6.0rc1`, which is how Python writes a release candidate.
    """
    tagged = re.fullmatch(
        r"(\d+\.\d+\.\d+)(?:-rc\.(\d+))?(?:-(\d+)-(g[0-9a-f]+))?(-dirty)?", described
    )
    if tagged:
        release, candidate, commits, commit, dirty = tagged.groups()
        if candidate:
            release += "rc" + candidate
        local = [part for part in (commits, commit, "dirty" if dirty else None) if part]
    else:
        # No release tag can be seen from this commit, as in a checkout without tags.
        release = "0.0.0"
        local = ["g" + part if i == 0 else part for i, part in enumerate(described.split("-"))]
    return release + ("+" + ".".join(local) if local else "")


class GenerateFromContract(BuildHookInterface):
    """Generates the messages and the stubs from the contract, before a wheel is put together."""

    def initialize(self, version: str, build_data: dict) -> None:
        root = Path(self.root)
        # An sdist holds the contract; in the repository it is the gateway-api module's.
        contract = root / "proto"
        if not contract.is_dir():
            contract = root.parent / "gateway-api" / "src" / "main" / "proto"
        with tempfile.TemporaryDirectory() as scratch:
            generate(contract, root / "src", Path(scratch) / "buf-validate.binpb")


def generate(contract: Path, into: Path, rules_file: Path) -> None:
    """Writes the generated packages under `into`/plurex, in place of what was there."""
    from grpc_tools import protoc

    for package in GENERATED:
        shutil.rmtree(into / "plurex" / package, ignore_errors=True)

    rules_file.write_bytes(rules_descriptor())
    protos = sorted(str(file.relative_to(contract)) for file in contract.rglob("*.proto"))
    services = [file for file in protos if file.endswith("_service.proto")]
    common = [
        "protoc",
        f"--proto_path={contract}",
        f"--proto_path={resources.files('grpc_tools') / '_proto'}",
        f"--descriptor_set_in={rules_file}",
    ]
    runs = (
        [f"--python_out={into}", f"--pyi_out={into}", *protos, "buf/validate/validate.proto"],
        [f"--grpc_python_out={into}", *services],
    )
    for run in runs:
        if protoc.main([*common, *run]) != 0:
            raise RuntimeError("protoc could not generate the client from the contract")

    shutil.move(into / "buf", into / "plurex" / "_buf")
    for package in GENERATED:
        top = into / "plurex" / package
        for directory in [top, *(found for found in top.rglob("*") if found.is_dir())]:
            (directory / "__init__.py").touch()
        for file in top.rglob("*.py*"):
            text = file.read_text(encoding="utf-8")
            if RULES_MODULE in text:
                file.write_text(text.replace(RULES_MODULE, RULES_MODULE_HERE), encoding="utf-8")


def rules_descriptor() -> bytes:
    """buf/validate/validate.proto and what it imports, as protoc reads a file it is not given.

    The contract's rules are written in that file's words. It comes from the protovalidate package,
    so the rules are generated from the file the validator itself was built with.
    """
    from google.protobuf import descriptor_pb2
    from protovalidate._gen.buf.validate import validate_pb

    files = descriptor_pb2.FileDescriptorSet()
    seen: set[str] = set()

    def add(file) -> None:
        if file.name in seen:
            return
        seen.add(file.name)
        for dependency in file.dependencies:
            add(dependency)
        files.file.append(descriptor_pb2.FileDescriptorProto.FromString(file.proto.to_binary()))

    add(validate_pb.desc())
    return files.SerializeToString()
