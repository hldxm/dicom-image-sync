import tempfile
import unittest
from pathlib import Path

from sync_testset.manifest import build_manifest, compare_manifests


class ManifestTest(unittest.TestCase):
    def test_detects_missing_extra_and_changed(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "a.bin").write_bytes(b"a")
            expected = build_manifest(root)
            (root / "a.bin").write_bytes(b"b")
            (root / "b.bin").write_bytes(b"b")
            failures = compare_manifests(expected, build_manifest(root))
        self.assertTrue(any("sha256 mismatch" in item for item in failures))
        self.assertTrue(any("extra file" in item for item in failures))


if __name__ == "__main__":
    unittest.main()
