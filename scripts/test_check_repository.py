import subprocess
import tempfile
import unittest
from pathlib import Path

from check_repository import APPROVED, check_index, violation


class RepositoryPolicyTest(unittest.TestCase):
    def test_source_and_synthetic_test_vectors_allowed(self):
        self.assertIsNone(violation("Test.kt", "new", b'floatArrayOf(1f, 0f)'))
        self.assertIsNone(violation("README.md", "new", "图库".encode()))

    def test_unreviewed_media_and_data_are_rejected(self):
        for path in ("photo.JPG", "index.sqlite", "faces.bin", "export.csv", "dump.jsonl", "photos.zip"):
            with self.subTest(path=path):
                self.assertIsNotNone(violation(path, "new", b"synthetic"))

    def test_binary_data_disguised_as_source_rejected(self):
        self.assertIsNotNone(violation("Data.kt", "new", b"abc\x00def"))
        self.assertIsNotNone(violation("Data.kt", "new", b"\xff"))

    def test_index_check_uses_staged_contents(self):
        with tempfile.TemporaryDirectory() as tmp:
            subprocess.run(["git", "init", "-q"], cwd=tmp, check=True)
            source = Path(tmp) / "sample.kt"
            source.write_text("val fixture = 1", encoding="utf-8")
            subprocess.run(["git", "add", "sample.kt"], cwd=tmp, check=True)
            source.write_bytes(b"synthetic\x00data")
            self.assertEqual([], check_index(tmp))
            subprocess.run(["git", "add", "sample.kt"], cwd=tmp, check=True)
            self.assertEqual([("sample.kt", "unapproved binary file")], check_index(tmp))

    def test_approved_assets_require_exact_path_and_blob(self):
        for path, oid in APPROVED.items():
            with self.subTest(path=path):
                self.assertIsNone(violation(path, oid, b""))
                self.assertIsNotNone(violation(path, "replacement", b"synthetic"))
                self.assertIsNotNone(violation("elsewhere/asset.png", oid, b""))


if __name__ == "__main__":
    unittest.main()
