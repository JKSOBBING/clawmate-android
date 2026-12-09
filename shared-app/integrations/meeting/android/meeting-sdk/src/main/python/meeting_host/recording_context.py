"""Bounded excerpts from explicitly selected local recording records."""

import json
import re

from . import store
from .persistence.documents import fingerprint

MAX_CONTEXT_CHARS = 12000
MAX_RECORDING_CHARS = 1800


def _search_terms(query):
    terms = {}
    for chunk in re.findall(r"[a-z0-9]+|[\u3400-\u9fff]+", query.casefold()):
        if chunk.isascii() or len(chunk) < 3:
            terms[chunk] = None
        else:
            terms.update(dict.fromkeys(chunk[i : i + 2] for i in range(len(chunk) - 1)))
    return tuple(terms)[:80]


def _extract(body, summary, terms, limit):
    segments = body.get("segments") or []
    names = body.get("speaker_names") or {}
    ranked = []
    for index, segment in enumerate(segments):
        text = str(segment.get("text") or "").strip()
        if not text:
            continue
        searchable = text.casefold()
        matches = [searchable.find(term) for term in terms if term in searchable]
        offset = max(0, min(matches) - 65) if matches else 0
        speaker = segment.get("speaker") or "unknown"
        display = names.get(speaker, speaker) if speaker != "unknown" else ""
        timestamp = segment.get("start")
        at = f"{int(timestamp) // 60:02d}:{int(timestamp) % 60:02d} " if isinstance(timestamp, (int, float)) and 0 <= timestamp < 86400 else ""
        label = f"{display[:48]}：" if display else ""
        excerpt = at + label + ("…" if offset else "") + text[offset : offset + 280]
        ranked.append((len(matches), index, excerpt))
    ranked.sort(key=lambda record: (-record[0], record[1]))
    text = "\n".join(record[2] for record in sorted(ranked[:6], key=lambda record: record[1]))
    if not text:
        text = str(body.get("transcript") or "").strip()
    summary_text = str(summary.get("text") or "").strip()
    prefix = "摘要：" + summary_text[:320] + "\n" if summary_text else ""
    return (prefix + text)[:limit].strip()


def context_for(ids, query):
    selected = list(dict.fromkeys(ids))[:12]
    if not selected:
        return dict(items=[])
    terms = _search_terms(query)
    budget = min(MAX_RECORDING_CHARS, MAX_CONTEXT_CHARS // len(selected))
    items = []
    with store.connection() as db:
        for mid in selected:
            row = db.execute(
                """SELECT m.id,m.title,m.created,m.summary,m.result,v.body FROM meetings m
                   JOIN meeting_meta x ON x.mid=m.id
                   LEFT JOIN document_heads h ON h.mid=m.id
                   LEFT JOIN document_versions v ON v.mid=h.mid AND v.revision=h.revision
                   WHERE m.id=? AND x.trashed_at IS NULL""",
                (mid,),
            ).fetchone()
            if row:
                body = json.loads(row["body"] or row["result"] or "null")
                summary = json.loads(row["summary"] or "null")
                if not isinstance(body, dict):
                    body = {}
                summary = summary if isinstance(summary, dict) else {}
                if summary.get("source_hash") and summary["source_hash"] != fingerprint(dict(
                    segments=body.get("segments") or [], speaker_names=body.get("speaker_names") or {},
                    audio_id=body.get("audio_id"),
                )):
                    summary = {}
                text = _extract(body, summary, terms, budget)
                if text:
                    items.append(dict(id=row["id"], title=row["title"][:200], created=row["created"], text=text))
    return dict(items=items)
