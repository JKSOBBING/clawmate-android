"""Durable offline SenseVoice segment boundaries, isolated per exact recording run."""

import json

from . import store
from .model_catalog import GROUPS


_VERSION = 1


def initialize():
    with store.connection() as db:
        db.executescript(
            """
            CREATE TABLE IF NOT EXISTS offline_transcription (
                mid TEXT PRIMARY KEY, audio_id TEXT NOT NULL, signature TEXT NOT NULL, plan TEXT
            );
            CREATE TABLE IF NOT EXISTS offline_transcription_segments (
                mid TEXT NOT NULL, ordinal INTEGER NOT NULL, body TEXT NOT NULL, PRIMARY KEY (mid, ordinal)
            );
            """
        )


def _stamp(path):
    info = path.stat()
    if not path.is_file():
        raise ValueError("录音或离线模型已变化")
    return [info.st_size, info.st_mtime_ns, info.st_ino]


def _identity(aid, document, audio_path, model_dir, language, separate_speakers, speakers):
    groups = ("basic", "speakers") if separate_speakers else ("basic",)
    return dict(
        version=_VERSION, audio_id=aid, revision=document["revision"], source_hash=document["source_hash"],
        audio=_stamp(audio_path), models={file: _stamp(model_dir / file) for group in groups for file in GROUPS[group]},
        language=language, separate_speakers=separate_speakers, speakers=speakers,
    )


def _read(mid):
    with store.connection() as db:
        return db.execute(
            """SELECT x.signature,x.plan,
                      (SELECT COUNT(*) FROM offline_transcription_segments s WHERE s.mid=x.mid) AS completed
               FROM offline_transcription x WHERE x.mid=?""",
            (mid,),
        ).fetchone()


def available(mid, aid, document, audio_path, model_dir):
    saved = _read(mid)
    if not saved or not saved["plan"] or not saved["completed"]:
        return None
    try:
        identity = json.loads(saved["signature"])
        actual = _identity(aid, document, audio_path, model_dir, identity["language"],
                           identity["separate_speakers"], identity["speakers"])
        if actual != identity:
            return None
    except (OSError, KeyError, TypeError, ValueError):
        return None
    return dict(completed=saved["completed"], language=identity["language"], separate_speakers=identity["separate_speakers"])


class SenseVoiceCheckpoint:
    def __init__(self, mid, aid, document, audio_path, model_dir, language, separate_speakers, speakers, action):
        self.mid = mid
        self.aid = aid
        self.inputs = (aid, document, audio_path, model_dir, language, separate_speakers, speakers)
        self.identity = _identity(*self.inputs)
        self.signature = json.dumps(self.identity, sort_keys=True, separators=(",", ":"))
        existing = available(mid, aid, document, audio_path, model_dir)
        if action == "resume":
            saved = _read(mid)
            if not existing or saved["signature"] != self.signature:
                raise ValueError("转写断点与当前录音、模型或设置不匹配，请重新转写")
        elif action == "start" and existing and _read(mid)["signature"] == self.signature:
            raise ValueError("本次录音有可继续的转写，请选择继续或重新转写")
        else:
            with store.connection() as db:
                db.execute("BEGIN IMMEDIATE")
                db.execute("DELETE FROM offline_transcription_segments WHERE mid=?", (mid,))
                db.execute("INSERT OR REPLACE INTO offline_transcription VALUES (?,?,?,NULL)",
                           (mid, aid, self.signature))

    def check_inputs(self):
        if _identity(*self.inputs) != self.identity:
            raise ValueError("录音或离线模型在转写期间已变化，请重新转写")

    def load_plan(self):
        saved = _read(self.mid)
        if not saved or saved["signature"] != self.signature:
            raise ValueError("转写断点已变化，请重新转写")
        return json.loads(saved["plan"]) if saved["plan"] else None

    def save_plan(self, regions, turns):
        plan = json.dumps([regions, turns], ensure_ascii=False, allow_nan=False)
        with store.connection() as db:
            changed = db.execute("UPDATE offline_transcription SET plan=? WHERE mid=? AND signature=? AND plan IS NULL",
                                 (plan, self.mid, self.signature)).rowcount
        if not changed:
            raise ValueError("转写断点已变化，请重新转写")

    def segments(self):
        with store.connection() as db:
            rows = db.execute(
                """SELECT s.ordinal,s.body FROM offline_transcription_segments s
                   JOIN offline_transcription p ON p.mid=s.mid
                   WHERE s.mid=? AND p.signature=? ORDER BY s.ordinal""",
                (self.mid, self.signature),
            ).fetchall()
        if any(index != row["ordinal"] for index, row in enumerate(rows)):
            raise ValueError("转写断点内容不完整，请重新转写")
        return [json.loads(row["body"]) for row in rows]

    def save_segment(self, ordinal, value):
        body = json.dumps(value, ensure_ascii=False, allow_nan=False)
        with store.connection() as db:
            changed = db.execute(
                """INSERT INTO offline_transcription_segments
                   SELECT mid,?,? FROM offline_transcription WHERE mid=? AND signature=?""",
                (ordinal, body, self.mid, self.signature),
            ).rowcount
        if not changed:
            raise ValueError("转写断点已变化，请重新转写")

    def clear_in(self, db):
        changed = db.execute("DELETE FROM offline_transcription WHERE mid=? AND signature=?",
                             (self.mid, self.signature)).rowcount
        if not changed:
            raise ValueError("转写断点已变化，请重新转写")
        db.execute("DELETE FROM offline_transcription_segments WHERE mid=?", (self.mid,))
