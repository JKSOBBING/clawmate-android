"""Durable microphone audio on the same stream protocol, without loading ASR."""

import asyncio
import json

from ..model_catalog import groups_ready


async def capture_only(ws, mid, api, language, separate_speakers, finish_transcription, notice=""):
    writer = None
    reserved = queued = False
    paused = False

    def snapshot(interrupted=False):
        return dict(audio_id=writer.aid, streaming_mode="capture_only", segments=[], transcript="",
                    recording_interrupted=interrupted, sensevoice_language=language,
                    transcription_complete=False, metrics=dict(audio_seconds=writer.count / 16000))

    try:
        api.reserve(mid)
        reserved = True
        hello = await asyncio.wait_for(ws.receive_json(), 30)
        if hello != dict(type="start", sample_rate=16000, channels=1, format="pcm_s16le"):
            raise ValueError("需要 16 kHz 单声道 PCM 音频")
        writer = api.capture_audio(mid)
        api.store.update(mid, status="recording", error=None)
        await ws.send_json(dict(type="ready", id=mid, audio_id=writer.aid, mode="capture_only", notice=notice))
        while True:
            message = await asyncio.wait_for(ws.receive(), 60)
            if message["type"] == "websocket.disconnect":
                raise api.WebSocketDisconnect()
            data = message.get("bytes")
            if data is not None:
                if paused or not data or len(data) % 2 or len(data) > 32000:
                    raise ValueError("无效的录音数据")
                if writer.count + len(data) // 2 > api.MAX_SECONDS * 16000:
                    raise ValueError("录音超过本机时长上限，已保留录入部分")
                writer.write(data)
                writer.checkpoint(snapshot())
                continue
            control = json.loads(message.get("text", "{}")).get("type")
            seconds = writer.count / 16000
            if control == "stop":
                break
            if control == "ping":
                await ws.send_json(dict(type="pong", audio_seconds=seconds))
            elif control in ("pause", "resume"):
                paused = control == "pause"
                state = "paused" if paused else "recording"
                writer.checkpoint(snapshot(), state, True)
                await ws.send_json(dict(type="paused" if paused else "resumed", audio_seconds=seconds))
            else:
                raise ValueError("不支持的录音操作")

        result = snapshot()
        seconds = result["metrics"]["audio_seconds"]
        writer.close(result, "completed")
        writer = None
        api.workspace.capture_model(mid, result)
        models = ("basic", "speakers") if separate_speakers else ("basic",)
        if finish_transcription and seconds > 0 and groups_ready(api.MODEL, *models):
            api.store.update(mid, status="processing", result=result, error=None)
            api.launch(api.process_job(mid, -1, False, "sensevoice", language=language,
                                       separate_speakers=separate_speakers))
            queued = True
        else:
            api.store.update(mid, status="recorded", result=result, error=None)
            if finish_transcription and seconds > 0:
                notice = "音频已保存，准备所需语音模型后可重新打开录音转写"
        await ws.send_json(dict(type="done", id=mid, audio_seconds=seconds,
                                transcription_complete=False, notice=notice))
    except (api.WebSocketDisconnect, asyncio.TimeoutError):
        if reserved and not queued:
            api.store.update(mid, status="interrupted", error="录音连接中断，可恢复已保存的音频")
    except Exception as error:
        if reserved and not queued:
            api.store.update(mid, status="interrupted" if writer else "failed", error=str(error))
        try:
            await ws.send_json(dict(type="error", message=str(error)))
        except Exception:
            pass
    finally:
        try:
            if writer:
                result = snapshot(True)
                writer.close(result, "interrupted")
                api.workspace.capture_model(mid, result)
                api.store.update(mid, result=result)
        finally:
            if reserved and not queued:
                api.active.discard(mid)
            try:
                await ws.close()
            except Exception:
                pass
