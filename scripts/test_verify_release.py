"""Tests that verify_release.py finds what it must find. Run with `python3 scripts/test_verify_release.py`."""

import gzip
import hashlib
import io
import json
import tarfile
import unittest
import zipfile

from verify_release import ADDED_BY_NUGET, CHECKSUMS, differing


def zipped(files: dict[str, bytes], date=(2027, 1, 1, 0, 0, 0), pack=zipfile.ZIP_DEFLATED) -> bytes:
    out = io.BytesIO()
    with zipfile.ZipFile(out, "w", pack) as archive:
        for name, content in files.items():
            archive.writestr(zipfile.ZipInfo(name, date), content, pack)
    return out.getvalue()


def tarred(files: dict[str, bytes], level: int = 9) -> bytes:
    out = io.BytesIO()
    with tarfile.open(fileobj=out, mode="w") as archive:
        for name, content in files.items():
            member = tarfile.TarInfo(name)
            member.size = len(content)
            archive.addfile(member, io.BytesIO(content))
    return gzip.compress(out.getvalue(), level)


def found(built: bytes, published: bytes, ignore: set[str] = frozenset()) -> list[str]:
    return differing(built, published, set(ignore))


class Differing(unittest.TestCase):
    def test_the_packing_alone_is_no_difference(self):
        files = {"a.class": b"a" * 500, "b.class": b"b" * 500}
        other = dict(reversed(files.items()))
        self.assertEqual(found(zipped(files), zipped(other, (2026, 5, 5, 5, 5, 4), zipfile.ZIP_STORED)), [])
        self.assertEqual(found(tarred(files, 1), tarred(files, 9)), [])

    def test_a_changed_an_added_and_a_missing_file_are_found(self):
        built = zipped({"a": b"1", "b": b"1"})
        self.assertEqual(found(built, zipped({"a": b"1", "b": b"2"})), ["b"])
        self.assertEqual(found(built, zipped({"a": b"1", "b": b"1", "c": b""})), ["c is only in the published file"])
        self.assertEqual(found(built, zipped({"a": b"1"})), ["b is not in the published file"])

    def test_a_change_inside_a_jar_inside_an_archive_is_found(self):
        def archive(content: bytes, checksum_of: bytes | None = None) -> bytes:
            jar = zipped({"A.class": content})
            return zipped({"x.jar": jar, "x.jar.sha256": hashlib.sha256(checksum_of or jar).hexdigest().encode()})

        self.assertEqual(found(archive(b"1"), archive(b"2")), ["x.jar!A.class"])
        self.assertEqual(found(archive(b"1"), archive(b"1", checksum_of=b"other")), ["x.jar.sha256"])

    def test_a_module_may_differ_only_by_the_checksums_of_its_own_jars(self):
        def archive(jar: bytes, named: bytes | None = None, needs: str = "x") -> bytes:
            sums = {kind: hashlib.new(kind, named or jar).hexdigest() for kind in CHECKSUMS}
            files = [{"url": "a.jar", "size": len(named or jar), **sums}]
            described = {"variants": [{"dependencies": [needs], "files": files}]}
            return zipped({"g/a.jar": jar, "g/a.module": json.dumps(described).encode()})

        one, other = zipped({"A.class": b"1"}), zipped({"A.class": b"1"}, (2026, 5, 5, 5, 5, 4))
        self.assertEqual(found(archive(one), archive(other)), [])
        self.assertEqual(found(archive(one), archive(other, named=one[:-1])), ["g/a.module"])
        self.assertEqual(found(archive(one), archive(other, needs="y")), ["g/a.module"])

        twice = json.dumps({"variants": []}).encode().replace(b"{", b'{"variants": [{"evil": 1}], ')
        plain = {"g/a.module": json.dumps({"variants": []}).encode()}
        self.assertEqual(found(zipped(plain), zipped({"g/a.module": twice})), ["g/a.module"])

    def test_a_file_that_is_no_archive_is_compared_whole(self):
        self.assertEqual(found(b"1", b"2"), ["the file itself"])
        self.assertEqual(found(zipped({"a": b"1"}), b"2"), ["the file itself"])

    def test_a_name_held_twice_is_refused(self):
        out = io.BytesIO(zipped({"a": b"1"}))
        with zipfile.ZipFile(out, "a") as archive, self.assertWarns(UserWarning):
            archive.writestr("a", b"2")
        self.assertEqual(found(zipped({"a": b"1"}), out.getvalue()), ["the file itself names a twice"])

    def test_data_that_is_in_no_file_is_found(self):
        built = zipped({"a": b"1", "b": b"2"})
        outside = ["the file itself holds data that is in none of its files"]
        self.assertEqual(found(built, b"#!/bin/sh\n" + built), outside)
        directory = built.index(b"PK\x01\x02")
        self.assertNotEqual(found(built, built[:directory] + b"hidden" + built[directory:]), [])
        commented = io.BytesIO(built)
        with zipfile.ZipFile(commented, "a") as archive:
            archive.comment = b"hidden"
        self.assertEqual(found(built, commented.getvalue()), outside)

    def test_a_file_behind_a_damaged_header_is_found(self):
        plain = gzip.decompress(tarred({"a": b"1"}))[:1024]
        more = gzip.decompress(tarred({"evil": b"2"}))
        damaged = b"evil" + b"x" * 508
        self.assertNotEqual(found(tarred({"a": b"1"}), gzip.compress(plain + damaged + more)), [])
        self.assertNotEqual(found(tarred({"a": b"1"}), gzip.compress(plain + b"\0" * 1024 + more)), [])

    def test_a_program_made_executable_is_found(self):
        def archive(mode: int) -> bytes:
            out = io.BytesIO()
            with tarfile.open(fileobj=out, mode="w") as opened:
                member = tarfile.TarInfo("a")
                member.mode = mode
                opened.addfile(member)
            return gzip.compress(out.getvalue())

        self.assertEqual(found(archive(0o644), archive(0o755)), ["a"])

    def test_only_the_signature_that_nuget_adds_is_passed_over(self):
        built, signed = zipped({"a": b"1"}), zipped({"a": b"1", ".signature.p7s": b"s"})
        self.assertEqual(found(built, signed, ADDED_BY_NUGET), [])
        self.assertEqual(found(built, signed), [".signature.p7s is only in the published file"])


if __name__ == "__main__":
    unittest.main()
