"""Exercise the release gates without any key, local networks or Windows build."""
import hashlib
import json
from pathlib import Path
import runpy
import sys
import tempfile
import unittest
from zipfile import ZIP_DEFLATED, ZIP_STORED, ZipFile

sys.path.insert(0, str(Path("tools").resolve()))
release = runpy.run_path("tools/release")


class PackageTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)

    def test_station_assets(self):
        expected = {
            "c3.tflite": "6e3ed8413ad00ae865fa4e910e3c2cba1fe1640996b0ba1c1f794c49ac944b44",
            "f4_896.tflite": "f50fa9f6cfde15629e8c8dd4de481f0589b5c9c3acc1fcd29105234155543e3f",
            "station-shapes.txt": "bf21e819d601a8fd76058f12815bbcbd1a71a41980e125543738768af8a03b37",
        }
        for name in release["MODELS"]:
            with self.subTest(asset=name):
                data = (release["LOCAL"] / name).read_bytes()
                self.assertEqual(hashlib.sha256(data).hexdigest(), expected[name])

    def test_release_news(self):
        version, _ = release["version"]()
        read = release["read_news"]
        self.assertEqual(read(version).keys(), {"zh", "zh-Hant", "en", "ja", "ko"})
        source = self.root / "news.json"
        lines = ["🖥" * 40, "Version 0.13.1", "修正。", "수정."]
        news = {lang: lines for lang in ("zh", "zh-Hant", "en", "ja", "ko")}
        data = dict(version=version, **news)
        source.write_text(json.dumps(data))
        self.assertEqual(read(version, source), news)
        invalid = [
            dict(data, version="0.0.0"), {k: v for k, v in data.items() if k != "zh"},
            dict(data, en=["Only one"]), dict(data, ja=lines + ["More"]),
        ]
        for value in (None, 1, " ", "a\nb", "a\tb", "a\u202eb", "a\u2028b", "🖥" * 41,
                      "https://example.org", "see www.example.org", "[more](here)", "<b>text</b>"):
            invalid.append(dict(data, ko=[value, *lines[1:]]))
        for bad in invalid:
            source.write_text(json.dumps(bad))
            with self.subTest(news=bad), self.assertRaises(ValueError):
                read(version, source)

    def test_installer_must_match_commit_version_and_digest(self):
        name, _ = release["version"]()
        filename = f"overlap-vr-setup-{name}-amd64.exe"
        exe = b"MZ\0NullsoftInst\0fixture"
        record = dict(commit="current", version=name, installer=filename,
                      sha256=hashlib.sha256(exe).hexdigest())
        for field in ("commit", "version", "installer", "sha256", None):
            with self.subTest(field=field):
                artifact = self.root / "windows.zip"
                meta = record.copy()
                if field:
                    meta[field] = "other"
                with ZipFile(artifact, "w") as z:
                    z.writestr("build/release.json", json.dumps(meta))
                    z.writestr("build/windows/" + filename, exe)
                folder = self.root / str(field)
                folder.mkdir()
                args = artifact, folder, "current", name
                if field:
                    with self.assertRaises(ValueError):
                        release["installer"](*args)
                else:
                    setup = release["installer"](*args)
                    self.assertEqual(setup.name, f"Overlap-VR-{name}-setup.exe")
                    self.assertEqual(setup.read_bytes(), exe)

    def test_android_must_be_able_to_map_both_models(self):
        apk = self.root / "headset.apk"
        for compressed in (True, False):
            with ZipFile(apk, "w") as z:
                for lib in ("libheadpose.so", "libhandles.so"):
                    z.writestr("lib/arm64-v8a/" + lib, b"test")
                z.writestr("assets/ml/station-shapes.txt", b"test", ZIP_DEFLATED)
                z.writestr("assets/ml/c3.tflite", b"test")
                z.writestr("assets/ml/f4_896.tflite", b"test", ZIP_DEFLATED if compressed else ZIP_STORED)
                z.writestr("assets/ml/c3_sm8850.tflite", b"test")
                z.writestr("assets/ml/f4_896_sm8850.tflite", b"test")
            if compressed:
                with self.assertRaisesRegex(ValueError, "uncompressed"):
                    release["model_files"](apk)
            else:
                self.assertEqual(len(release["model_files"](apk)), 5)


if __name__ == "__main__":
    unittest.main()
