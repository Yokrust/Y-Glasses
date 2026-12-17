"""Configuración por variables de entorno (prefijo YGLASS_)."""

from __future__ import annotations

import os
from dataclasses import dataclass

from .stt import DEFAULT_WHISPER_PROMPT


def _get(name: str, default: str | None = None) -> str | None:
    value = os.environ.get(f"YGLASS_{name}")
    return value if value not in (None, "") else default


@dataclass(frozen=True)
class Settings:
    stt_backend: str = "mock"  # mock | faster-whisper
    whisper_model: str = "base"  # tiny | base | small | medium | large-v3 ...
    stt_language: str | None = "es"  # None = autodetectar
    whisper_prompt: str | None = DEFAULT_WHISPER_PROMPT  # initial_prompt de Whisper; None = sin prompt
    whisper_device: str = "auto"  # auto (CPU en Mac) | cpu | mps (GPU de Apple, ~2× más rápido) | cuda
    whisper_compute_type: str | None = None  # None = int8 en CPU, float16 en mps/cuda
    vlm_backend: str = "mock"  # mock | ollama | gemini
    ollama_url: str = "http://localhost:11434"
    ollama_model: str = "gemma3:4b"
    gemini_model: str = "gemini-3.1-flash-lite"
    gemini_thinking: str | None = "minimal"  # minimal | low | medium | high | none (no enviar)
    gemini_api_key: str | None = None
    gemini_fallback_model: str | None = None  # p. ej. gemini-3.5-flash-lite; None = sin fallback
    vlm_hedge_ms: int = 1200  # sin primer token en este tiempo → se lanza el fallback en paralelo
    memory_turns: int = 3  # preguntas/respuestas anteriores que se pasan al VLM (0 = sin memoria)
    hud_max_lines: int = 3
    hud_chars_per_line: int = 34
    frame_max_age_s: float = 10.0
    auth_token: str | None = None

    @classmethod
    def from_env(cls) -> "Settings":
        d = cls()
        lang = _get("STT_LANGUAGE", d.stt_language)
        thinking = _get("GEMINI_THINKING", d.gemini_thinking)
        prompt = _get("WHISPER_PROMPT", d.whisper_prompt)
        return cls(
            stt_backend=_get("STT", d.stt_backend),
            whisper_model=_get("WHISPER_MODEL", d.whisper_model),
            stt_language=None if lang == "auto" else lang,
            whisper_prompt=None if prompt == "none" else prompt,
            whisper_device=_get("WHISPER_DEVICE", d.whisper_device),
            whisper_compute_type=_get("WHISPER_COMPUTE"),
            vlm_backend=_get("VLM", d.vlm_backend),
            ollama_url=_get("OLLAMA_URL", d.ollama_url),
            ollama_model=_get("OLLAMA_MODEL", d.ollama_model),
            gemini_model=_get("GEMINI_MODEL", d.gemini_model),
            gemini_thinking=None if thinking == "none" else thinking,
            gemini_api_key=_get("GEMINI_API_KEY") or os.environ.get("GEMINI_API_KEY"),
            gemini_fallback_model=_get("GEMINI_FALLBACK_MODEL"),
            vlm_hedge_ms=int(_get("VLM_HEDGE_MS", str(d.vlm_hedge_ms))),
            memory_turns=int(_get("MEMORY_TURNS", str(d.memory_turns))),
            hud_max_lines=int(_get("HUD_MAX_LINES", str(d.hud_max_lines))),
            hud_chars_per_line=int(_get("HUD_CHARS_PER_LINE", str(d.hud_chars_per_line))),
            frame_max_age_s=float(_get("FRAME_MAX_AGE_S", str(d.frame_max_age_s))),
            auth_token=_get("TOKEN"),
        )
