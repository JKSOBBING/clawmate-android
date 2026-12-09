"""WebSocket mode selection; implementations share one runtime."""

from typing import Literal
from fastapi import APIRouter, WebSocket
from ..live_sensevoice import dual_stream
from ..model_catalog import groups_ready
from ..streaming.capture_only import capture_only
from ..streaming.paraformer import paraformer_stream
from .schemas import SenseVoiceLanguage


def router(services):
    router = APIRouter(prefix="/api/v1", tags=["audio"])

    @router.websocket("/meetings/{mid}/stream")
    async def stream(
        ws: WebSocket,
        mid: str,
        compare_qwen: bool = False,
        mode: Literal["paraformer", "sensevoice_dual", "capture_only"] = "sensevoice_dual",
        sensevoice_language: SenseVoiceLanguage | None = None,
        separate_speakers: bool = False,
        finish_transcription: bool = False,
    ):
        await ws.accept()
        if mode == "capture_only":
            return await capture_only(ws, mid, services, sensevoice_language or "auto", separate_speakers,
                                      finish_transcription)
        if mode == "sensevoice_dual":
            if sensevoice_language is not None and not groups_ready(services.MODEL, "basic"):
                return await capture_only(ws, mid, services, sensevoice_language, separate_speakers,
                                          finish_transcription, "SenseVoice 模型未准备，本次仅录音")
            return await dual_stream(ws, mid, services, sensevoice_language)
        return await paraformer_stream(ws, mid, services, compare_qwen)

    return router
