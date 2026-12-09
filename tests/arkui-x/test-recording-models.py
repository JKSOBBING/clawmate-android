"""Regressions for the HarmonyOS-compatible recording model download and import."""

import hashlib
import io
import json
import sys
import tempfile
import threading
import unittest
from pathlib import Path
from unittest.mock import patch

SDK = Path(__file__).resolve().parents[2] / "shared-app/integrations/meeting/android/meeting-sdk/src/main"
sys.path.insert(0, str(SDK / "python"))

from meeting_host.model_catalog import GROUPS, RECORDING_SPEAKERS, groups_ready, speaker_model_files
from meeting_host.recording_models import RecordingModels, USER_AGENT, normalize_source


class RecordingModelTest(unittest.TestCase):
    def setUp(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.data = b"fake model"
        self.manifest = {
            "base_url": "https://models.invalid/releases",
            "files": [dict(name="sensevoice.int8.onnx", path="sensevoice/model.int8.onnx",
                           label="转写", bytes=len(self.data), sha256=hashlib.sha256(self.data).hexdigest())],
        }
        self.lock = threading.Lock()
        self.directory = root / "models"
        self.models = RecordingModels(root, self.directory, self.manifest, self.lock)
        self.target = self.directory / "sensevoice/model.int8.onnx"

    def prepare(self, open_url):
        self.models.begin("downloading", "")
        with patch("meeting_host.recording_models.urllib.request.urlopen", side_effect=open_url):
            self.models.prepare(self.models.source())
        self.assertFalse(self.lock.locked())

    def test_source_normalization_and_persistence(self):
        bundled = json.loads((SDK / "assets/model-sources.json").read_text("utf-8"))["recording"]
        repo = "https://modelscope.cn/models/fengerhu1/recording-analysis-models"
        self.assertEqual(normalize_source(repo + "/files/"), bundled["base_url"])
        self.assertEqual([file["name"] for file in bundled["files"]],
                         ["sensevoice.int8.onnx", "tokens.txt", "silero_vad.onnx", "segmentation.int8.onnx", "speaker.onnx"])
        for invalid in ("file:///tmp", "https://name@host/", "https://host/?q=1", "https://host/#x"):
            with self.assertRaises(ValueError):
                self.models.save_source(invalid)
        self.assertEqual(self.models.save_source("http://mirror.invalid:81/models/"), "http://mirror.invalid:81/models")
        reopened = RecordingModels(self.directory.parent, self.directory, self.manifest, self.lock)
        self.assertEqual(reopened.source(), "http://mirror.invalid:81/models")

    def test_download_uses_saved_source_and_rechecks_existing_cache(self):
        def download(request, **_):
            self.assertEqual(request.full_url, "https://mirror.invalid/release/sensevoice.int8.onnx")
            self.assertEqual(request.get_header("User-agent"), USER_AGENT)
            return io.BytesIO(self.data)

        self.models.save_source("https://mirror.invalid/release")
        self.prepare(download)
        self.assertEqual(self.target.read_bytes(), self.data)
        self.assertEqual(self.models.status()["ready_count"], 1)
        self.assertEqual(self.models.status()["percent"], 100)
        self.prepare(lambda *_args, **_kwargs: self.fail("A validated file was downloaded again"))

    def test_bad_download_and_cancel_leave_no_partial_file(self):
        self.prepare(lambda *_args, **_kwargs: io.BytesIO(b"x" * len(self.data)))
        self.assertEqual(self.models.status()["state"], "failed")
        self.assertFalse(self.target.exists())
        self.assertFalse(list(self.directory.rglob("*.recording-part")))

        def cancel(*_args, **_kwargs):
            self.models.cancel()
            return io.BytesIO(self.data)

        self.prepare(cancel)
        self.assertEqual(self.models.status()["state"], "cancelled")
        self.assertFalse(list(self.directory.rglob("*.recording-part")))

    def test_import_validates_before_replacing_and_retains_legacy_speaker_support(self):
        valid = self.directory.parent / "valid.part"
        invalid = self.directory.parent / "invalid.part"
        valid.write_bytes(self.data)
        invalid.write_bytes(b"x" * len(self.data))
        with self.assertRaises(ValueError):
            self.models.import_files([valid, invalid])
        self.assertFalse(self.target.exists())
        self.models.import_files([valid])
        self.assertEqual(self.target.read_bytes(), self.data)

        for file in GROUPS["speakers"]:
            path = self.directory / file
            path.parent.mkdir(parents=True, exist_ok=True)
            path.touch()
        self.assertTrue(groups_ready(self.directory, "speakers"))
        self.assertEqual(speaker_model_files(self.directory), GROUPS["speakers"])
        for file in RECORDING_SPEAKERS:
            (self.directory / file).touch()
        self.assertEqual(speaker_model_files(self.directory), RECORDING_SPEAKERS)


if __name__ == "__main__":
    unittest.main()
