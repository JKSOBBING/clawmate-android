"""Compare bounded local speech windows with versioned features."""

import hashlib
import json
import math
import re
import wave
from dataclasses import dataclass
from pathlib import Path
from typing import Optional

from . import store


SAMPLE_RATE = 16000
WINDOW_MIN = 2 * SAMPLE_RATE
WINDOW_MAX = 3 * SAMPLE_RATE
MAX_WINDOWS = 3
FEATURE_REVISION = "campp-16k-isolated-mean-v1"
RECORDING_FEATURE_REVISION = "eres2net-16k-isolated-mean-v1"
MAX_SAVED_FEATURES = 96
FEATURE_VERSION = re.compile(
    f"(?:{re.escape(FEATURE_REVISION)}|{re.escape(RECORDING_FEATURE_REVISION)}):[0-9a-f]{{64}}")
UNKNOWN_SPEAKERS = {"unknown", "未确认", "未区分"}
UNCERTAIN_SEGMENTS = {"overlap", "unconfirmed"}


@dataclass(frozen=True)
class VoiceprintSample:
    mid: str
    audio_id: str
    speaker: str
    segments: list
    audio: Optional[Path] = None


def initialize():
    with store.connection() as connection:
        connection.execute(
            """CREATE TABLE IF NOT EXISTS recording_voice_features (
                mid TEXT NOT NULL, audio_id TEXT NOT NULL, speaker TEXT NOT NULL,
                alignment TEXT NOT NULL, version TEXT NOT NULL, vector TEXT NOT NULL,
                PRIMARY KEY (mid, audio_id, speaker, alignment)
            )"""
        )


def _alignment(segments):
    # Text and display names aren't evidence for an acoustic window. Reassignment
    # and changes to overlap status or timing must select a different cache key.
    timeline = []
    for row in segments:
        start, end = row.get("start"), row.get("end")
        if all(isinstance(number, (int, float)) and math.isfinite(number) for number in (start, end)):
            timeline.append((float(start), float(end), str(row.get("speaker") or ""),
                             row.get("speaker_status") in UNCERTAIN_SEGMENTS))
    raw = json.dumps(sorted(timeline), separators=(",", ":"), ensure_ascii=False)
    return hashlib.sha256(raw.encode()).hexdigest()


def saved_speakers(mid, audio_id, segments):
    if not audio_id:
        return []
    with store.connection() as connection:
        rows = connection.execute(
            "SELECT speaker,alignment,version FROM recording_voice_features WHERE mid=? AND audio_id=?",
            (mid, audio_id),
        ).fetchall()
    if not rows:
        return []
    alignment = _alignment(segments)
    return sorted({row["speaker"] for row in rows
                   if row["alignment"] == alignment and FEATURE_VERSION.fullmatch(row["version"])})


def _valid_vector(vector):
    return isinstance(vector, list) and 0 < len(vector) <= 2048 and all(
        isinstance(value, (int, float)) and math.isfinite(value) and abs(value) <= 1.0001 for value in vector
    ) and any(vector)


def _read_feature(key):
    with store.connection() as connection:
        row = connection.execute(
            "SELECT version,vector FROM recording_voice_features WHERE mid=? AND audio_id=? AND speaker=? AND alignment=?",
            key,
        ).fetchone()
    if not row or not FEATURE_VERSION.fullmatch(row["version"]):
        return None
    try:
        vector = json.loads(row["vector"])
        return (row["version"], vector) if _valid_vector(vector) else None
    except (ValueError, TypeError):
        return None


def _save_features(features):
    with store.connection() as connection:
        connection.execute("BEGIN IMMEDIATE")
        for key, version, vector in features:
            mid, audio_id, _, _ = key
            asset = connection.execute(
                """SELECT 1 FROM audio_assets a JOIN meetings m ON m.id=a.mid
                   WHERE a.mid=? AND a.id=?""", (mid, audio_id),
            ).fetchone()
            if not asset:
                continue
            connection.execute(
                "INSERT OR REPLACE INTO recording_voice_features VALUES (?,?,?,?,?,?)",
                (*key, version, json.dumps(vector, separators=(",", ":"), allow_nan=False)),
            )
            connection.execute(
                """DELETE FROM recording_voice_features WHERE mid=? AND rowid NOT IN
                   (SELECT rowid FROM recording_voice_features WHERE mid=? ORDER BY rowid DESC LIMIT ?)""",
                (mid, mid, MAX_SAVED_FEATURES),
            )


def _union(intervals):
    merged = []
    for left, right in sorted(intervals):
        if merged and left <= merged[-1][1]:
            merged[-1] = (merged[-1][0], max(right, merged[-1][1]))
        else:
            merged.append((left, right))
    return merged


def speech_windows(segments, speaker, frames):
    """Use intervals attributed only to this speaker and skip overlapping samples."""
    if speaker.casefold() in UNKNOWN_SPEAKERS:
        return []
    attributed, excluded = [], []
    for row in segments:
        start, end = row.get("start"), row.get("end")
        if not all(isinstance(number, (int, float)) and math.isfinite(number) for number in (start, end)):
            continue
        left = round(max(0, min(start, frames / SAMPLE_RATE)) * SAMPLE_RATE)
        right = round(max(0, min(end, frames / SAMPLE_RATE)) * SAMPLE_RATE)
        if right <= left:
            continue
        destination = attributed if row.get("speaker") == speaker and row.get("speaker_status") not in UNCERTAIN_SEGMENTS else excluded
        destination.append((left, right))
    excluded = _union(excluded)
    candidates = []
    cursor = 0
    for left, right in _union(attributed):
        while cursor < len(excluded) and excluded[cursor][1] <= left:
            cursor += 1
        index = cursor
        while index < len(excluded) and excluded[index][0] < right and left < right:
            other_left, other_right = excluded[index]
            if other_left > left:
                candidates.append((left, other_left))
            left = max(left, other_right)
            index += 1
        if left < right:
            candidates.append((left, right))
    windows = []
    for left, right in sorted(candidates, key=lambda pair: (-(pair[1] - pair[0]), pair[0])):
        while right - left >= WINDOW_MIN and len(windows) < MAX_WINDOWS:
            end = min(left + WINDOW_MAX, right)
            windows.append((left, end))
            left = end
        if len(windows) == MAX_WINDOWS:
            break
    return windows


def cosine(left, right):
    if len(left) != len(right) or not len(left):
        return None
    if not all(math.isfinite(value) for value in left) or not all(math.isfinite(value) for value in right):
        return None
    norm = math.sqrt(math.fsum(value * value for value in left) * math.fsum(value * value for value in right))
    if not norm:
        return None
    return max(-1.0, min(1.0, math.fsum(a * b for a, b in zip(left, right)) / norm))


def _model_state(model):
    value = model.stat()
    return value.st_dev, value.st_ino, value.st_size, value.st_mtime_ns, value.st_ctime_ns


def _signature(model):
    snapshot = _model_state(model)
    digest = hashlib.sha256()
    with model.open("rb") as source:
        for chunk in iter(lambda: source.read(256 * 1024), b""):
            digest.update(chunk)
    if _model_state(model) != snapshot:
        raise ValueError("模型内容已变更")
    return snapshot, digest.hexdigest()


def _feature(extractor, audio, segments, speaker):
    import numpy as np

    with wave.open(str(audio), "rb") as reader:
        if (reader.getframerate(), reader.getnchannels(), reader.getsampwidth()) != (SAMPLE_RATE, 1, 2):
            raise ValueError("原音频与本机声纹特征版本不兼容")
        vectors = []
        for start, end in speech_windows(segments, speaker, reader.getnframes()):
            reader.setpos(start)
            samples = reader.readframes(end - start)
            if len(samples) != (end - start) * 2:
                raise ValueError("原音频片段不完整")
            pcm = np.frombuffer(samples, dtype="<i2").astype(np.float32) / 32768
            vector = extractor.embedding(pcm)
            if vector is not None:
                if vector.ndim != 1 or not np.isfinite(vector).all():
                    raise ValueError("声纹向量格式不兼容")
                vectors.append(vector)
    if vectors:
        return np.mean(vectors, axis=0)
    return None


def _compared(left, right, version):
    score = cosine(left, right)
    if score is None:
        raise ValueError("声纹向量格式不兼容")
    model = "ERes2Net" if version.startswith(RECORDING_FEATURE_REVISION + ":") else "CAM++"
    return dict(status="compared", message="已比较所选的两份声纹，结果仅表示样本的相似程度。",
                similarity=round(score, 4), model=model, version=version)


def compare(model, left, right):
    try:
        samples = (left, right)
        keys = [(item.mid, item.audio_id, item.speaker, _alignment(item.segments)) for item in samples]
        cached = [_read_feature(key) for key in keys]
        if cached[0] and cached[1] and cached[0][0] == cached[1][0]:
            return _compared(cached[0][1], cached[1][1], cached[0][0])
        if any(not cache and item.audio is None for cache, item in zip(cached, samples)):
            return dict(status="missing_audio", message="有一侧缺少原音频和已保存的声纹。")
        if all(cached) and all(item.audio is None for item in samples):
            raise ValueError("声纹模型版本不一致，且原音频已移除")
        if not model.is_file():
            return dict(status="missing_model", message="请先在录音设置中下载说话人区分模型。")

        from .live_speakers import LiveSpeakers

        snapshot, identity = _signature(model)
        revision = RECORDING_FEATURE_REVISION if model.name == "speaker.onnx" else FEATURE_REVISION
        version = f"{revision}:{identity}"
        if any(item.audio is None and (not cache or cache[0] != version)
               for cache, item in zip(cached, samples)):
            raise ValueError("原音频已移除，保存的声纹与当前模型版本不一致")
        extractor = LiveSpeakers(model)
        features, updated = [], []
        for key, cache, item in zip(keys, cached, samples):
            if cache and cache[0] == version:
                features.append(cache[1])
                continue
            value = _feature(extractor, item.audio, item.segments, item.speaker)
            if value is None:
                return dict(status="insufficient_speech", message="有一侧缺少至少两秒清晰且无重叠的说话片段。")
            vector = value.tolist()
            if not _valid_vector(vector):
                raise ValueError("声纹向量格式不兼容")
            features.append(vector)
            updated.append((key, version, vector))
        if _model_state(model) != snapshot:
            raise ValueError("比较期间模型已变更，请重试")
        result = _compared(features[0], features[1], version)
        if updated:
            _save_features(updated)
        return result
    except FileNotFoundError:
        return dict(status="missing_audio", message="原音频或本机模型已移除，请刷新后重试。")
    except (OSError, ValueError, RuntimeError, wave.Error, EOFError):
        return dict(status="incompatible", message="音频或模型的特征版本不兼容，请使用同一设备上的说话人模型重试。")
