"""The package's version, read from what git says of the commit or from what a release says."""

from __future__ import annotations

import importlib.util
from pathlib import Path

import pytest

# hatch_build.py is the build's own file, beside pyproject.toml, and no part of the package.
_spec = importlib.util.spec_from_file_location(
    "hatch_build", Path(__file__).parent.parent / "hatch_build.py"
)
hatch_build = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(hatch_build)


@pytest.mark.parametrize(
    ("described", "version"),
    [
        # A release, and a pre-release of it.
        ("0.6.0", "0.6.0"),
        ("0.6.0-rc.1", "0.6.0rc1"),
        ("1.12.3-rc.10", "1.12.3rc10"),
        # A commit that is not a release: the local part keeps it off PyPI.
        ("0.4.0-5-g6bcf489", "0.4.0+5.g6bcf489"),
        ("0.4.0-5-g6bcf489-dirty", "0.4.0+5.g6bcf489.dirty"),
        ("0.6.0-dirty", "0.6.0+dirty"),
        ("0.6.0-rc.1-5-g6bcf489", "0.6.0rc1+5.g6bcf489"),
        ("0.6.0-rc.2-dirty", "0.6.0rc2+dirty"),
        # No release tag can be seen from the commit.
        ("6bcf489", "0.0.0+g6bcf489"),
        ("6bcf489-dirty", "0.0.0+g6bcf489.dirty"),
        # A tag that is not a release's is not read as one.
        ("0.6.0-beta.1", "0.0.0+g0.6.0.beta.1"),
    ],
)
def test_the_version_is_what_git_describes_as_python_writes_it(described: str, version: str):
    assert hatch_build.python_version(described) == version


def test_a_release_and_its_pre_releases_are_in_order():
    from packaging.version import Version

    candidate = Version(hatch_build.python_version("0.6.0-rc.2"))
    assert candidate.is_prerelease
    assert Version(hatch_build.python_version("0.6.0-rc.1")) < candidate
    assert candidate < Version(hatch_build.python_version("0.6.0"))
    assert Version(hatch_build.python_version("0.5.0")) < candidate
