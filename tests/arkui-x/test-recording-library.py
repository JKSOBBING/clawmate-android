"""Host-side regression tests for revision-safe changes to the local meeting store."""

from concurrent.futures import ThreadPoolExecutor
import asyncio
import json
import os
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
from unittest.mock import patch
import wave


ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "shared-app/integrations/meeting/android/meeting-sdk/src/main/python"))

with TemporaryDirectory() as data_dir, patch.dict(os.environ, {"MEETING_DATA": data_dir}):
    from meeting_host import audio_store, handoff, history_store, recording_deletion, store, voiceprints
    from meeting_host.persistence import documents, schema
    from meeting_host.recording_context import context_for
    from meeting_host.streaming.capture_only import capture_only


class RecordingLibraryTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.data = Path(directory.name)
        root_patch = patch.object(store, "ROOT", self.data)
        root_patch.start()
        self.addCleanup(root_patch.stop)
        self.restart()

    def restart(self):
        store.initialize()
        schema.initialize()
        documents.recover_recordings()
        handoff.initialize()

    def take(self, title, text):
        mid = store.create(title)["id"]
        aid, audio = audio_store.allocate(mid, "upload")
        with wave.open(str(audio), "wb") as stream:
            stream.setparams((1, 2, 16000, 0, "NONE", "not compressed"))
            stream.writeframes(bytes(16000 * 2 * 3))
        audio_store.update(aid, "completed", 3)
        documents.begin_audio(mid, aid)
        result = dict(audio_id=aid, segments=[dict(text=text, start=0, end=3, speaker="speaker_01")])
        documents.capture_model(mid, result)
        document = documents.document(mid)
        store.update(mid, status="ready", result=result, summary=dict(
            text=f"{title} 的纪要", source_hash=document["source_hash"],
        ))
        return mid, aid, audio

    def test_delete_survives_process_restart_and_preserves_imported_text_identity(self):
        mid, aid, audio = self.take("公开样例", "文字与原有导入回执继续可用")
        other, other_aid, other_audio = self.take("其他录音", "其他音频不能删除")
        document = documents.document(mid)
        original_export = handoff.export(mid, document["revision"], document["source_hash"])
        original_summary = store.get(mid)["summary"]
        original_versions = documents.versions(mid)
        self.assertEqual(audio_store.path(other, other_aid), other_audio)
        self.assertTrue(audio_store.info(mid, aid)["available"])

        unlink_original = Path.unlink

        def interrupt(path, *args, **kwargs):
            if path == audio:
                raise PermissionError("simulate interruption between tombstone and unlink")
            return unlink_original(path, *args, **kwargs)

        with patch.object(Path, "unlink", interrupt):
            self.assertEqual(audio_store.remove_recording_audio(mid), {"deleted": 1, "cleanup_pending": True})
        self.assertTrue(audio.is_file())
        self.assertFalse(audio_store.info(mid, aid)["available"])
        with self.assertRaisesRegex(ValueError, "已删除"):
            audio_store.path(mid, aid)

        self.restart()
        self.assertFalse(audio.exists())
        self.assertTrue(other_audio.is_file())
        self.assertEqual(audio_store.remove_recording_audio(mid), {"deleted": 0, "cleanup_pending": False})
        self.assertEqual(store.get(mid)["summary"], original_summary)
        self.assertEqual(documents.versions(mid), original_versions)
        self.assertEqual(documents.document(mid), document)
        self.assertEqual(handoff.export(mid, document["revision"], document["source_hash"]), original_export)
        row = next(item for item in history_store.listing(view="all")["items"] if item["id"] == mid)
        self.assertEqual((row["audio_available"], row["audio_deleted"]), (False, True))
        self.assertNotIn("audio_path", row)
        self.assertIn("文字与原有导入回执继续可用", context_for([mid], "文字")["items"][0]["text"])

    def test_pending_recovery_blocks_delete_and_owned_draft_retry_is_stable(self):
        lesson = "626e90df-1803-4884-835a-e1477c7ae6a2"
        with ThreadPoolExecutor(max_workers=4) as pool:
            ids = set(pool.map(lambda _: history_store.create_draft("recording", lesson), range(8)))
        self.assertEqual(len(ids), 1)
        mid = ids.pop()
        aid, audio = audio_store.allocate(mid, "recording")
        with wave.open(str(audio), "wb") as stream:
            stream.setparams((1, 2, 16000, 0, "NONE", "not compressed"))
            stream.writeframes(bytes(16000 * 2 * 3))
        audio_store.update(aid, "interrupted", 3, {"segments": [dict(text="已保留中断文字")]})
        with self.assertRaisesRegex(ValueError, "恢复中断录音"):
            audio_store.remove_recording_audio(mid)
        self.assertTrue(audio.is_file())
        history_store.batch([mid], "trash")
        with self.assertRaisesRegex(ValueError, "回收站"):
            history_store.create_draft("recording", lesson)
        history_store.batch([mid], "restore")
        self.assertEqual(history_store.create_draft("recording", lesson), mid)

    def test_context_is_bounded_and_local_dates_use_half_open_ranges(self):
        selected = []
        for index in range(14):
            mid, _, _ = self.take(str(index), "课堂中的演示资料：" + "练习好题目" * 400)
            selected.append(mid)
        with store.connection() as connection:
            for mid, date in zip(selected, [
                "2026-12-06T15:59:59+00:00", "2026-12-06T16:00:00+00:00",
                "2026-12-07T15:59:59+00:00", "2026-12-07T16:00:00+00:00",
            ]):
                connection.execute("UPDATE meetings SET created=? WHERE id=?", (date, mid))
        rows = history_store.listing(view="all", since="2026-12-07T00:00:00+08:00",
                                     until="2026-12-08T00:00:00+08:00", sort="created")["items"]
        self.assertEqual({item["id"] for item in rows}, set(selected[1:3]))
        history_store.batch([selected[3]], "trash")
        excerpts = context_for(selected, "演示资料")["items"]
        self.assertEqual({item["id"] for item in excerpts}, set(selected[:12]) - {selected[3]})
        self.assertLessEqual(sum(len(item["text"]) for item in excerpts), 12000)
        self.assertTrue(all(set(item) == {"id", "title", "created", "text"} for item in excerpts))

    def test_speaker_rename_keeps_audio_summary_and_prior_transcript(self):
        mid, aid, audio = self.take("讲座", "继续读下一段")
        before = documents.document(mid)
        summary = store.get(mid)["summary"]

        renamed = documents.rename_speakers(mid, before["revision"], before["source_hash"], {"speaker_01": "老师"})
        self.assertEqual(renamed["transcript"], "[老师] 继续读下一段")
        self.assertEqual(renamed["segments"], before["segments"])
        self.assertEqual(renamed["audio_id"], aid)
        self.assertTrue(audio.is_file())
        self.assertEqual(store.get(mid)["summary"], summary)
        with self.assertRaisesRegex(ValueError, "转写已更新"):
            documents.rename_speakers(mid, before["revision"], before["source_hash"], {"speaker_01": "旧称呼"})
        self.assertEqual(documents.document(mid), renamed)

    def test_voice_windows_exclude_other_speakers_and_reject_mismatched_features(self):
        segments = [
            dict(start=0, end=13, speaker="left"),
            dict(start=2, end=5, speaker="right"),
            dict(start=8, end=9, speaker="left", speaker_status="overlap"),
            dict(start=11, end=13, speaker="unknown"),
        ]
        windows = voiceprints.speech_windows(segments, "left", 16_000 * 13)
        self.assertEqual(windows, [(80_000, 128_000), (0, 32_000), (144_000, 176_000)])
        self.assertEqual(voiceprints.speech_windows(segments, "unknown", 16_000 * 13), [])
        self.assertIsNone(voiceprints.cosine([0.2, 0.3], [0.1]))
        self.assertIsNone(voiceprints.cosine([float("nan")], [1]))
        self.assertAlmostEqual(voiceprints.cosine([0.6, 0.8], [0.6, 0.8]), 1)
        left = voiceprints.VoiceprintSample("left", "fixture", "one", [], self.data / "left.wav")
        right = voiceprints.VoiceprintSample("right", "fixture", "two", [], self.data / "right.wav")
        self.assertEqual(voiceprints.compare(self.data / "missing.onnx", left, right)["status"], "missing_model")

        model = self.data / "model.onnx"
        model.write_bytes(b"version-one")
        fake_module = SimpleNamespace(LiveSpeakers=lambda path: self.assertEqual(path, model))
        with patch.dict(sys.modules, {"meeting_host.live_speakers": fake_module}):
            with patch.object(voiceprints, "_feature", return_value=SimpleNamespace(tolist=lambda: [0.6, 0.8])):
                compared = voiceprints.compare(model, left, right)
            self.assertEqual(compared["status"], "compared")
            self.assertAlmostEqual(compared["similarity"], 1)
            self.assertTrue(compared["version"].startswith(voiceprints.FEATURE_REVISION + ":"))
            self.assertNotIn("embedding", compared)
            with patch.object(voiceprints, "_feature", side_effect=[
                SimpleNamespace(tolist=lambda: [0.6, 0.8]), SimpleNamespace(tolist=lambda: [0.8]),
            ]):
                self.assertEqual(voiceprints.compare(model, left, right)["status"], "incompatible")

            def change_model(*_args):
                model.write_bytes(b"changed-model-version")
                return SimpleNamespace(tolist=lambda: [0.6, 0.8])

            with patch.object(voiceprints, "_feature", side_effect=change_model):
                self.assertEqual(voiceprints.compare(model, left, right)["status"], "incompatible")

    def test_same_recording_saved_voiceprints_remain_after_audio_only_delete(self):
        mid, aid, audio = self.take("样例", "说话人甲")
        segments = [
            dict(start=0, end=3, speaker="speaker_01", text="说话人甲"),
            dict(start=3, end=6, speaker="speaker_02", text="说话人乙"),
        ]
        documents.capture_model(mid, dict(audio_id=aid, segments=segments))
        left = voiceprints.VoiceprintSample(mid, aid, "speaker_01", segments, audio)
        right = voiceprints.VoiceprintSample(mid, aid, "speaker_02", segments, audio)
        model = self.data / "fixture-model.onnx"
        model.write_bytes(b"same-version")
        fake_module = SimpleNamespace(LiveSpeakers=lambda _path: None)
        with patch.dict(sys.modules, {"meeting_host.live_speakers": fake_module}), patch.object(
            voiceprints, "_feature", side_effect=[
                SimpleNamespace(tolist=lambda: [0.8, 0.6]), SimpleNamespace(tolist=lambda: [0.6, 0.8]),
            ],
        ):
            result = voiceprints.compare(model, left, right)
        self.assertEqual(result["status"], "compared")
        self.assertAlmostEqual(result["similarity"], 0.96)
        self.assertEqual(voiceprints.saved_speakers(mid, aid, segments), ["speaker_01", "speaker_02"])

        audio_store.remove_recording_audio(mid)
        self.restart()
        self.assertFalse(audio.exists())
        renamed = [dict(row, text="仅修改文字") for row in segments]
        saved_left = voiceprints.VoiceprintSample(mid, aid, "speaker_01", renamed)
        saved_right = voiceprints.VoiceprintSample(mid, aid, "speaker_02", renamed)
        self.assertEqual(voiceprints.compare(self.data / "no-model.onnx", saved_left, saved_right), result)
        self.assertEqual(voiceprints.saved_speakers(mid, aid, renamed), ["speaker_01", "speaker_02"])
        reassigned = [segments[0], dict(segments[1], speaker="speaker_01")]
        stale_left = voiceprints.VoiceprintSample(mid, aid, "speaker_01", reassigned)
        self.assertEqual(voiceprints.compare(model, stale_left, saved_right)["status"], "missing_audio")
        self.assertEqual(voiceprints.saved_speakers(mid, aid, reassigned), [])

        self.assertTrue(recording_deletion.delete_recording(mid)["deleted"])
        self.assertEqual(voiceprints.saved_speakers(mid, aid, renamed), [])

    def test_selecting_sensevoice_language_changes_model_and_diarization_is_optional(self):
        loaded = []
        fake_sherpa = SimpleNamespace(OfflineRecognizer=SimpleNamespace(
            from_sense_voice=lambda **args: loaded.append(args["language"]) or object(),
        ))
        with patch.dict(sys.modules, {"sherpa_onnx": fake_sherpa, "numpy": SimpleNamespace()}):
            from meeting_host.engine import Engine

            engine = Engine()
            model = engine.sensevoice("en")
            self.assertIs(engine.sensevoice("en"), model)
            self.assertIsNot(engine.sensevoice("yue"), model)
            self.assertEqual(loaded, ["en", "yue"])
            engine.vad = lambda _audio: [(0.0, 1.0)]
            engine.decode_sensevoice = lambda _audio, language: "sample in " + language

            def diarize(*_args):
                self.fail("disabled diarization must not load its speaker models")

            engine.diarize = diarize
            plain = engine.process([0] * 16000, compare=False, offline_model="sensevoice",
                                   language="ja", separate_speakers=False)
            self.assertEqual(plain["segments"][0]["text"], "sample in ja")
            self.assertEqual(plain["segments"][0]["speaker"], "unknown")
            self.assertEqual(plain["engines"]["diarization"], "disabled")
            engine.diarize = lambda *_args: [dict(start=0, end=1, speaker="speaker_00")]
            separated = engine.process([0] * 16000, compare=False, offline_model="sensevoice",
                                       language="ko", separate_speakers=True)
            self.assertEqual(separated["segments"][0]["speaker"], "speaker_00")
            self.assertEqual(loaded, ["en", "yue", "ja", "ko"])

    def test_capture_without_models_saves_only_audio_and_can_pause_then_resume(self):
        mid = history_store.create_draft("recording")
        output = []
        pcm = b"\x00\x00" * 6400

        class Socket:
            def __init__(self):
                self.messages = iter([{"bytes": pcm}, {"text": json.dumps({"type": "pause"})},
                                      {"text": json.dumps({"type": "resume"})}, {"bytes": pcm},
                                      {"text": json.dumps({"type": "stop"})}])

            async def receive_json(self):
                return dict(type="start", sample_rate=16000, channels=1, format="pcm_s16le")

            async def receive(self):
                return dict(type="websocket.receive", **next(self.messages))

            async def send_json(self, message):
                output.append(message)

            async def close(self):
                output.append(dict(type="closed"))

        active = set()

        def create_writer(mid):
            aid, file = audio_store.allocate(mid, "recording")
            writer = audio_store.CaptureWriter(mid, aid, file)
            documents.begin_audio(mid, aid)
            return writer

        runtime = SimpleNamespace(
            store=store, workspace=documents, MODEL=self.data / "no-models", MAX_SECONDS=3600,
            WebSocketDisconnect=type("WebSocketDisconnect", (Exception,), {}),
            active=active, reserve=active.add, capture_audio=create_writer,
        )
        # The runtime has deliberately no recognizer or task scheduler. Saving alone must work.
        asyncio.run(capture_only(Socket(), mid, runtime, "zh", False, False))
        saved = store.get(mid)
        self.assertEqual(saved["status"], "recorded", saved.get("error"))
        self.assertFalse(saved["result"]["transcription_complete"])
        self.assertIn(saved["result"]["audio_id"], {row["id"] for row in audio_store.listing(mid)})
        with wave.open(str(audio_store.path(mid)), "rb") as wave_file:
            self.assertEqual(wave_file.getnframes(), 12800)
        self.assertEqual([row["type"] for row in output], ["ready", "paused", "resumed", "done", "closed"])
        self.assertFalse(output[-2]["transcription_complete"])
        self.assertFalse(active)


if __name__ == "__main__":
    unittest.main()
