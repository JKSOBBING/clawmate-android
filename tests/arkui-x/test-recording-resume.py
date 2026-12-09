"""Exercise the native runtime, real engine segment loop and durable resume store."""

import asyncio
from contextlib import contextmanager
import os
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
from threading import Event
from types import SimpleNamespace
import unittest
from unittest.mock import patch


ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "shared-app/integrations/meeting/android/meeting-sdk/src/main/python"))


class HttpError(Exception):
    def __init__(self, status_code, detail):
        self.status_code = status_code
        super().__init__(detail)


class Disconnected(Exception):
    pass


SAMPLES = range(96000)


@contextmanager
def fakes(stubs):
    previous = {name: sys.modules.get(name) for name in stubs}
    sys.modules.update(stubs)
    try:
        yield
    finally:
        for name, module in previous.items():
            if module is None:
                del sys.modules[name]
            else:
                sys.modules[name] = module


with TemporaryDirectory() as data, patch.dict(os.environ, {"MEETING_DATA": data}), fakes({
    "numpy": SimpleNamespace(),
    "sherpa_onnx": SimpleNamespace(),
    "soundfile": SimpleNamespace(read=lambda path, dtype: (SAMPLES, 16000)),
    "scipy.signal": SimpleNamespace(resample_poly=None),
    "fastapi": SimpleNamespace(HTTPException=HttpError, WebSocketDisconnect=Disconnected),
}):
    from meeting_host.engine import Engine
    with fakes({"meeting_host.clawmate_engine": SimpleNamespace(Engine=Engine)}):
        from meeting_host.runtime import MeetingRuntime
    from meeting_host import audio_store, sensevoice_checkpoint, store
    from meeting_host.model_catalog import GROUPS
    from meeting_host.persistence import documents, tasks


class ModelFixture(Engine):
    def __init__(self):
        super().__init__()
        self.vad_runs = 0
        self.decoded = []
        self.first_started = Event()
        self.allow_first = Event()
        self.pause_first = False

    def vad(self, samples):
        self.vad_runs += 1
        return [(0, 2), (2, 4), (4, 6)]

    def sensevoice(self, language):
        return None

    def decode_sensevoice(self, samples, language):
        start = samples[0] // 16000
        self.decoded.append(start)
        if start == 0 and self.pause_first:
            self.first_started.set()
            if not self.allow_first.wait(3):
                raise RuntimeError("test did not release decoder")
        return f"{language} {start}"


class RecordingResumeTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        data = Path(directory.name)
        root = patch.object(store, "ROOT", data)
        root.start()
        self.addCleanup(root.stop)
        self.models = data / "models"
        for name in GROUPS["basic"]:
            model = self.models / name
            model.parent.mkdir(parents=True, exist_ok=True)
            model.write_bytes(b"synthetic")

    def open_runtime(self):
        engine = ModelFixture()
        runtime = MeetingRuntime(engine)
        runtime.MODEL = self.models
        runtime.initialize()
        self.addCleanup(runtime.close)
        return runtime, engine

    def recording(self):
        mid = store.create("Offline sample")["id"]
        aid, path = audio_store.allocate(mid, "upload")
        path.write_bytes(b"synthetic audio")
        audio_store.update(aid, "completed", 6)
        documents.begin_audio(mid, aid)
        baseline = dict(audio_id=aid, segments=[dict(start=0, end=2, text="model draft", speaker="speaker_01")])
        documents.capture_model(mid, baseline)
        model_revision = documents.document(mid)
        documents.save_document(mid, model_revision["revision"], model_revision["source_hash"],
                                [dict(text="manual draft", speaker="speaker_01")], {"speaker_01": "Learner"})
        old = documents.document(mid)
        summary = dict(text="original summary", source_hash=old["source_hash"])
        store.update(mid, status="ready", result=baseline, summary=summary)
        return mid, aid, path, old, summary

    def body(self, aid, action, language="zh"):
        return SimpleNamespace(audio_id=aid, transcription_action=action, speakers=-1, compare=False,
                               offline_model="sensevoice", separate_speakers=False,
                               sensevoice_language=language, refinement_profile_id=None)

    async def await_jobs(self, runtime):
        await asyncio.wait_for(asyncio.gather(*runtime.tasks), timeout=3)

    async def test_stop_restart_service_and_resume_only_remaining_intervals(self):
        runtime, engine = self.open_runtime()
        mid, aid, _, old, summary = self.recording()
        engine.pause_first = True
        receipt = await runtime.reprocess(mid, self.body(aid, "start"))
        try:
            self.assertTrue(await asyncio.to_thread(engine.first_started.wait, 2))
            tasks.cancel(receipt["task_id"])
        finally:
            engine.allow_first.set()
        await self.await_jobs(runtime)
        self.assertEqual(tasks.task(receipt["task_id"])["status"], "cancelled")
        self.assertEqual(engine.decoded, [0])
        self.assertEqual(documents.document(mid), old)
        self.assertEqual(store.get(mid)["summary"], summary)

        resumed, new_engine = self.open_runtime()
        self.assertEqual(resumed.meeting(mid)["transcription_checkpoint"],
                         dict(completed=1, language="zh", separate_speakers=False))
        with self.assertRaisesRegex(HttpError, "不匹配"):
            await resumed.reprocess(mid, self.body(aid, "resume", "en"))
        with self.assertRaisesRegex(HttpError, "继续或重新"):
            await resumed.reprocess(mid, self.body(aid, "start"))
        receipt = await resumed.reprocess(mid, self.body(aid, "resume"))
        await self.await_jobs(resumed)
        self.assertEqual(tasks.task(receipt["task_id"])["status"], "completed")
        self.assertEqual(new_engine.vad_runs, 0)
        self.assertEqual(new_engine.decoded, [2, 4])
        final = resumed.meeting(mid)
        self.assertEqual([row["text"] for row in final["document"]["segments"]], ["zh 0", "zh 2", "zh 4"])
        self.assertTrue(final["transcription_complete"])
        self.assertIsNone(final["summary"])
        self.assertNotIn("transcription_checkpoint", final)
        self.assertIn(old["revision"], [version["revision"] for version in documents.versions(mid)])

    async def test_source_mismatch_is_hidden_and_restart_discards_prior_segments(self):
        runtime, model = self.open_runtime()
        mid, aid, path, document, _ = self.recording()
        checkpoint = sensevoice_checkpoint.SenseVoiceCheckpoint(
            mid, aid, document, path, self.models, "zh", False, -1, "start")
        checkpoint.save_plan([(0, 2)], [])
        checkpoint.save_segment(0, dict(start=0, end=2, text="old checkpoint"))
        path.write_bytes(b"different synthetic audio")
        self.assertNotIn("transcription_checkpoint", runtime.meeting(mid))
        with self.assertRaisesRegex(HttpError, "不匹配"):
            await runtime.reprocess(mid, self.body(aid, "resume"))
        receipt = await runtime.reprocess(mid, self.body(aid, "restart"))
        await self.await_jobs(runtime)
        self.assertEqual(tasks.task(receipt["task_id"])["status"], "completed")
        self.assertEqual(model.vad_runs, 1)
        self.assertEqual(model.decoded, [0, 2, 4])


if __name__ == "__main__":
    unittest.main()
