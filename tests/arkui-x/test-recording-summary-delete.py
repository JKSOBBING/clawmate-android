"""Compare-and-set recording summaries and durable whole-record erasure."""

import os
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch


ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "shared-app/integrations/meeting/android/meeting-sdk/src/main/python"))
with TemporaryDirectory() as data, patch.dict(os.environ, {"MEETING_DATA": data}):
    from meeting_host import audio_store, handoff, history_store, recording_deletion, recording_summaries, store
    from meeting_host.persistence import documents, metadata, schema, tasks


class RecordingSummaryDeletionTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.data = Path(directory.name).resolve()
        root_patch = patch.object(store, "ROOT", self.data)
        root_patch.start()
        self.addCleanup(root_patch.stop)
        self.restart()

    def restart(self):
        store.initialize()
        schema.initialize()
        handoff.initialize()

    def take(self, lesson_id=None):
        mid = history_store.create_draft("upload", lesson_id)
        aid, path = audio_store.allocate(mid, "upload")
        path.write_bytes(b"isolated audio fixture")
        audio_store.update(aid, "completed", 3)
        documents.begin_audio(mid, aid)
        result = dict(audio_id=aid, segments=[dict(text="合成课时转写", start=0, end=3, speaker="speaker_1")])
        documents.capture_model(mid, result)
        current = documents.document(mid)
        summary = dict(text="旧版摘要", source_hash=current["source_hash"], source="local")
        store.update(mid, result=result, summary=summary, status="ready")
        return mid, aid, path

    def test_cloud_summary_refuses_a_new_transcript_or_newer_summary(self):
        mid, _, _ = self.take()
        document = documents.document(mid)
        revision, fingerprint = document["revision"], document["source_hash"]
        expected = dict(text="确认的云端摘要", source_hash=fingerprint, source="cloud")
        self.assertEqual(recording_summaries.save_cloud(mid, revision, fingerprint, expected["text"], "旧版摘要", "local"), expected)
        self.assertEqual(store.get(mid)["summary"], expected)
        with self.assertRaisesRegex(ValueError, "摘要已更新"):
            recording_summaries.save_cloud(mid, revision, fingerprint, "迟到的第二个摘要", "旧版摘要", "local")
        self.assertEqual(store.get(mid)["summary"], expected)
        result = store.get(mid)["result"]
        store.update(mid, result=dict(result, transcription_complete=False))
        with self.assertRaisesRegex(ValueError, "完成录音转写"):
            recording_summaries.save_cloud(mid, revision, fingerprint, "未完成转写的摘要", expected["text"], "cloud")
        store.update(mid, result=result)
        new_segment = [dict(text="用户改了正文", speaker="speaker_1")]
        documents.save_document(mid, revision, fingerprint, new_segment, {})
        with self.assertRaisesRegex(ValueError, "正文已更新"):
            recording_summaries.save_cloud(mid, revision, fingerprint, "旧正文的摘要", "", "")
        self.assertIsNone(store.get(mid)["summary"])

    def test_whole_delete_cleans_audio_stored_under_a_root_alias(self):
        alias = self.data / ".." / self.data.name
        self.assertNotEqual(alias, self.data)
        self.assertEqual(alias.resolve(), self.data)
        with patch.object(store, "ROOT", alias):
            mid, _, audio = self.take()
            self.assertTrue(audio.exists())
            self.assertFalse(recording_deletion.delete_recording(mid)["cleanup_pending"])
            self.assertFalse(audio.exists())

    def test_whole_delete_retries_audio_and_releases_only_the_original_classroom_binding(self):
        lesson = "31ae95da-e5d0-4ff8-a4ed-4eee700e40ce"
        mid, _, path = self.take(lesson)
        unrelated, _, unrelated_audio = self.take()
        classroom_notes = self.data / "classroom-notes"
        classroom_notes.write_text("合成随堂笔记", encoding="utf-8")
        document = documents.document(mid)
        receipt = handoff.export(mid, document["revision"], document["source_hash"])
        snapshot = self.data / "independent-handoff-snapshot.json"
        snapshot.write_text(receipt["payload"], encoding="utf-8")
        tasks.Job(mid, "summary", {}).finish("completed")

        with patch.object(recording_deletion, "_unlink_regular", side_effect=PermissionError("deferred")):
            result = recording_deletion.delete_recording(mid)
        self.assertEqual(result, dict(id=mid, deleted=True, cleanup_pending=True, lesson_id=lesson))
        self.assertTrue(path.exists())
        with self.assertRaises(KeyError):
            store.get(mid)
        with self.assertRaises(KeyError):
            documents.document(mid)
        self.assertEqual(tasks.tasks(mid), [])
        metadata.set_metadata(mid, {"tags": ["late request"]})
        with store.connection() as db:
            self.assertIsNone(db.execute("SELECT mid FROM meeting_meta WHERE mid=?", (mid,)).fetchone())

        replacement = history_store.create_draft("recording", lesson)
        self.assertNotEqual(replacement, mid)
        self.restart()
        self.assertFalse(path.exists())
        self.assertTrue(unrelated_audio.exists())
        self.assertEqual(store.get(unrelated)["status"], "ready")
        self.assertEqual(history_store.create_draft("recording", lesson), replacement)
        self.assertEqual(recording_deletion.delete_recording(mid),
                         dict(id=mid, deleted=True, cleanup_pending=False, lesson_id=lesson))
        self.assertEqual(classroom_notes.read_text(encoding="utf-8"), "合成随堂笔记")
        self.assertEqual(snapshot.read_text(encoding="utf-8"), receipt["payload"])

    def test_whole_delete_does_not_follow_an_unowned_wav_or_erase_a_working_recording(self):
        mid, aid, path = self.take()
        other, _, other_audio = self.take()
        store.update(mid, status="recording")
        with self.assertRaisesRegex(ValueError, "仍在运行"):
            recording_deletion.delete_recording(mid)
        self.assertTrue(path.exists())
        store.update(mid, status="ready")
        with store.connection() as db:
            db.execute("UPDATE audio_assets SET path=? WHERE id=?", (str(other_audio), aid))
        result = recording_deletion.delete_recording(mid)
        self.assertTrue(result["cleanup_pending"])
        self.assertFalse(path.exists())
        self.assertTrue(other_audio.exists())
        self.assertEqual(store.get(other)["status"], "ready")


if __name__ == "__main__":
    unittest.main()
