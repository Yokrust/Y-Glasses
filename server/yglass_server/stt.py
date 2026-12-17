"""Backends de voz a texto (STT)."""

from __future__ import annotations

import asyncio
import logging
from typing import Protocol

import numpy as np

log = logging.getLogger(__name__)

TARGET_RATE = 16_000


class STT(Protocol):
    name: str

    async def transcribe(self, pcm16: bytes, sample_rate: int = TARGET_RATE) -> str: ...


def pcm16_to_float(pcm16: bytes, sample_rate: int = TARGET_RATE) -> np.ndarray:
    """PCM 16 bit LE mono → float32 [-1, 1] a 16 kHz (re-muestrea si hace falta)."""
    if len(pcm16) % 2:
        pcm16 = pcm16[:-1]
    audio = np.frombuffer(pcm16, dtype="<i2").astype(np.float32) / 32768.0
    if sample_rate != TARGET_RATE and audio.size:
        n_out = int(round(audio.size * TARGET_RATE / sample_rate))
        x_old = np.linspace(0.0, 1.0, num=audio.size, endpoint=False)
        x_new = np.linspace(0.0, 1.0, num=n_out, endpoint=False)
        audio = np.interp(x_new, x_old, audio).astype(np.float32)
    return audio


class MockSTT:
    """Devuelve un texto fijo: sirve para probar el pipeline sin modelos."""

    name = "mock"

    def __init__(self, text: str = "¿Qué estoy viendo?") -> None:
        self.text = text

    async def transcribe(self, pcm16: bytes, sample_rate: int = TARGET_RATE) -> str:
        return self.text if pcm16 else ""


class FasterWhisperSTT:
    """Whisper vía faster-whisper (CTranslate2). Corre en CPU en Mac y en CPU/GPU en Linux."""

    def __init__(self, model_size: str = "base", language: str | None = "es") -> None:
        from faster_whisper import WhisperModel  # import perezoso: dependencia opcional

        self.name = f"faster-whisper:{model_size}"
        self.language = language
        log.info("Cargando Whisper '%s'…", model_size)
        self.model = WhisperModel(model_size, device="auto", compute_type="int8")
        # Precalentar: la primera transcripción paga la inicialización (~1,5 s extra).
        segments, _ = self.model.transcribe(np.zeros(TARGET_RATE, dtype=np.float32), vad_filter=False)
        list(segments)

    async def transcribe(self, pcm16: bytes, sample_rate: int = TARGET_RATE) -> str:
        audio = pcm16_to_float(pcm16, sample_rate)
        if audio.size < TARGET_RATE // 4:  # < 250 ms: nada útil
            return ""

        def run() -> str:
            segments, _info = self.model.transcribe(
                audio,
                language=self.language,
                beam_size=1,
                temperature=0.0,  # sin reintentos con más temperatura: ~1 s menos y no mejoran el texto
                vad_filter=True,
                condition_on_previous_text=False,
            )
            return " ".join(s.text.strip() for s in segments).strip()

        return await asyncio.to_thread(run)


def build_stt(backend: str, model_size: str, language: str | None) -> STT:
    if backend == "mock":
        return MockSTT()
    if backend == "faster-whisper":
        return FasterWhisperSTT(model_size, language)
    raise ValueError(f"STT desconocido: {backend!r} (usa mock | faster-whisper)")
