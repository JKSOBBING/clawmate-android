"""Commit an approved remote text summary only to its original document."""

import json

from . import store
from .persistence import documents


def save_cloud(mid, revision, source_hash, text, expected_text, expected_source):
    if not text.strip():
        raise ValueError("摘要为空")
    with store.connection() as db:
        db.execute("BEGIN IMMEDIATE")
        row = db.execute(
            """SELECT m.status,m.summary,m.result,x.trashed_at
               FROM meetings m LEFT JOIN meeting_meta x ON x.mid=m.id WHERE m.id=?""",
            (mid,),
        ).fetchone()
        if row is None or row["trashed_at"] or row["status"] in ("recording", "processing", "summarizing", "interrupted"):
            raise ValueError("录音已变化，摘要未保存")
        current = documents._current(db, mid)
        if current["revision"] != revision or documents.fingerprint(current) != source_hash:
            raise ValueError("正文已更新，请重新生成摘要")
        result = json.loads(row["result"]) if row["result"] else None
        if isinstance(result, dict) and result.get("transcription_complete") is False:
            raise ValueError("请先完成录音转写")
        if not any(segment["text"].strip() for segment in current["segments"]):
            raise ValueError("暂无可整理的转写文字")
        prior = json.loads(row["summary"]) if row["summary"] else None
        prior = prior or {}
        if prior.get("text", "") != expected_text or prior.get("source", "") != expected_source:
            raise ValueError("摘要已更新，请重新载入再生成")
        summary = dict(text=text, source_hash=source_hash, source="cloud")
        db.execute("UPDATE meetings SET status='ready',summary=?,error=NULL WHERE id=?",
                   (json.dumps(summary, ensure_ascii=False), mid))
    return summary
