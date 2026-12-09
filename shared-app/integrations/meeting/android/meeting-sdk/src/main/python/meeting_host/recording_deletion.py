"""Erase a native recording while keeping independent classroom and handoff data."""

import logging
import re
from pathlib import Path

from . import store
from .persistence.common import now


_ID = re.compile(r"[0-9a-f]{32}")
_LOGGER = logging.getLogger(__name__)
_WORKING = ("recording", "processing", "summarizing")
_RECORDING_AUDIO = ("preparing", "recording", "paused", "finalizing")
_RECORD_ROWS = (
    "workspace_tasks", "document_versions", "document_heads", "audio_heads", "audio_assets", "meeting_meta",
    "offline_transcription_segments", "offline_transcription", "recording_voice_features",
)


def initialize():
    with store.connection() as db:
        db.executescript(
            """
            CREATE TABLE IF NOT EXISTS recording_deletions (
                mid TEXT PRIMARY KEY, lesson_id TEXT, deleted_at TEXT NOT NULL
            );
            CREATE TABLE IF NOT EXISTS recording_delete_files (
                mid TEXT NOT NULL, path TEXT NOT NULL, PRIMARY KEY (mid, path)
            );
            """
        )
    cleanup_pending_files()


def delete_recording(mid):
    if not _ID.fullmatch(mid):
        raise ValueError("录音编号无效")
    with store.connection() as db:
        db.execute("BEGIN IMMEDIATE")
        tombstone = db.execute("SELECT lesson_id FROM recording_deletions WHERE mid=?", (mid,)).fetchone()
        if tombstone is None:
            meeting = db.execute(
                """SELECT m.status, m.audio, x.classroom_lesson_id
                   FROM meetings m LEFT JOIN meeting_meta x ON x.mid=m.id WHERE m.id=?""",
                (mid,),
            ).fetchone()
            if meeting is None:
                return dict(id=mid, deleted=False, cleanup_pending=False)
            assets = db.execute("SELECT path,state FROM audio_assets WHERE mid=?", (mid,)).fetchall()
            if meeting["status"] in _WORKING or any(row["state"] in _RECORDING_AUDIO for row in assets):
                raise ValueError("录音或整理任务仍在运行，请先停止后删除")
            lesson_id = meeting["classroom_lesson_id"]
            paths = {row["path"] for row in assets if row["path"]}
            if meeting["audio"]:
                paths.add(meeting["audio"])
            db.executemany("INSERT OR IGNORE INTO recording_delete_files VALUES (?,?)", ((mid, path) for path in paths))
            db.execute("INSERT INTO recording_deletions VALUES (?,?,?)", (mid, lesson_id, now()))
            for table in _RECORD_ROWS:
                db.execute("DELETE FROM " + table + " WHERE mid=?", (mid,))
            db.execute("DELETE FROM meetings WHERE id=?", (mid,))
        else:
            lesson_id = tombstone["lesson_id"]
    result = dict(id=mid, deleted=True, cleanup_pending=cleanup_pending_files(mid))
    if lesson_id:
        result["lesson_id"] = lesson_id
    return result


def cleanup_pending_files(mid=None):
    storage = store.ROOT.absolute()
    root = storage.resolve()
    with store.connection() as db:
        db.execute("BEGIN IMMEDIATE")
        rows = db.execute(
            "SELECT mid,path FROM recording_delete_files" + (" WHERE mid=?" if mid is not None else ""),
            (mid,) if mid is not None else (),
        ).fetchall()
        for row in rows:
            path = row["path"]
            try:
                relative = _owned_path(storage, row["mid"], path) or _owned_path(root, row["mid"], path)
                if relative is None:
                    _LOGGER.warning("Skipped recording file outside its storage path")
                    continue
                shared = db.execute(
                    """SELECT 1 FROM audio_assets WHERE path=? AND state!='deleted'
                       UNION ALL SELECT 1 FROM meetings WHERE audio=? LIMIT 1""",
                    (path, path),
                ).fetchone()
                if shared:
                    _LOGGER.warning("Skipped recording file referenced by an active recording")
                    continue
                _unlink_regular(root, relative)
                db.execute("DELETE FROM recording_delete_files WHERE mid=? AND path=?", (row["mid"], path))
            except (OSError, ValueError) as error:
                # The committed recording stays deleted. Startup or an explicit retry
                # can retry only these paths, never a directory or a different recording.
                _LOGGER.warning("Recording file cleanup will retry: %s (%s)",
                                type(error).__name__, getattr(error, "errno", None))
        return db.execute(
            "SELECT 1 FROM recording_delete_files" + (" WHERE mid=?" if mid is not None else "") + " LIMIT 1",
            (mid,) if mid is not None else (),
        ).fetchone() is not None


def _owned_path(root, mid, value):
    path = Path(value)
    if not path.is_absolute() or not path.is_relative_to(root):
        return None
    relative = path.relative_to(root)
    directories, filename = relative.parts[:-1], relative.name
    if filename == mid + ".wav" and directories in ((), ("audio",)):
        return relative  # Legacy Android data used a recording-keyed WAV.
    if directories == ("audio", mid) and filename.endswith(".wav") and _ID.fullmatch(filename[:-4]):
        return relative
    return None


def _unlink_regular(root, relative):
    # Android stores these takes in the app-private directory. Resolve the
    # validated path before unlinking and reject any symlink or special file.
    target = root / relative
    if target.resolve() != target or (target.exists() and not target.is_file()):
        raise ValueError("unsafe recording path")
    target.unlink(missing_ok=True)
