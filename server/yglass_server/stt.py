"""Backends de voz a texto (STT)."""

from __future__ import annotations

import asyncio
import logging
from typing import Protocol

import numpy as np

log = logging.getLogger(__name__)

TARGET_RATE = 16_000

# initial_prompt para Whisper: vocabulario del dominio. Con `base` baja el WER de las frases cortas
# de 19,6 % a 18,1 % (CPU) y de 18,5 % a 16,7 % (MPS) sin coste de latencia; una frase descriptiva
# ("Preguntas cortas a unas gafas…") lo empeoraba. Ver tools/bench_stt.py.
DEFAULT_WHISPER_PROMPT = "Tornillo, tuerca, arandela, llave, milímetros, cartel, letrero, inglés."


class STT(Protocol):
    name: str

    async def transcribe(self, pcm16: bytes, sample_rate: int = TARGET_RATE) -> str: ...


def partial_token_limit(seconds: float) -> int:
    """Tokens máximos para transcribir `seconds` de voz en un parcial.

    Se habla a ~3 palabras/s (~5 tokens/s en español); con margen, 12 tokens/s + 10. Sin tope,
    Whisper a veces entra en bucle ("¿Tú? ¿Tú? ¿Tú?…") y un parcial de 4 s tardaba 5 s en
    vez de 0,5 s, bloqueando los siguientes."""
    return int(seconds * 12) + 10


async def transcribe_partial(stt: STT, pcm16: bytes, sample_rate: int = TARGET_RATE) -> str:
    """Transcripción de una ventana corta para `transcript_partial`. Usa `stt.transcribe_partial`
    si el backend lo tiene (Whisper: tokens acotados); si no, `transcribe`."""
    fn = getattr(stt, "transcribe_partial", None)
    return await (fn or stt.transcribe)(pcm16, sample_rate)


# detect_speech_end: el VAD corrió y no encontró voz (None = el backend no tiene VAD).
NO_SPEECH = -1


async def detect_speech_end(stt: STT, pcm16: bytes, sample_rate: int = TARGET_RATE) -> int | None:
    """ms desde el principio del audio hasta el final de la última voz según el VAD del backend.

    Sirve para medir cuánto silencio esperó el detector de fin de voz de las gafas
    (`trailing_silence_ms = audio_ms − speech_end_ms`). None si el backend no tiene VAD (mock);
    NO_SPEECH si lo tiene y no oyó voz. Nunca lanza: es solo para el log."""
    fn = getattr(stt, "speech_end_ms", None)
    if fn is None or not pcm16:
        return None
    try:
        return await fn(pcm16, sample_rate)
    except Exception:  # noqa: BLE001 - una medida del log no debe romper la respuesta
        log.debug("VAD de fin de voz fallido", exc_info=True)
        return None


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

    def __init__(self, model_size: str = "base", language: str | None = "es",
                 initial_prompt: str | None = None, device: str = "auto",
                 compute_type: str | None = None) -> None:
        from faster_whisper import WhisperModel  # import perezoso: dependencia opcional

        # En GPU (mps/cuda) float16; en CPU int8, que es lo más rápido.
        compute_type = compute_type or ("float16" if device in ("mps", "cuda") else "int8")
        self.name = (f"faster-whisper:{model_size}"
                     + ("" if device == "auto" else f" ({device}/{compute_type})")
                     + (" +prompt" if initial_prompt else ""))
        self.language = language
        self.initial_prompt = initial_prompt
        log.info("Cargando Whisper '%s' en %s/%s…", model_size, device, compute_type)
        self.model = WhisperModel(model_size, device=device, compute_type=compute_type)
        # Precalentar: la primera transcripción paga la inicialización (~1,5 s extra).
        segments, _ = self.model.transcribe(np.zeros(TARGET_RATE, dtype=np.float32), vad_filter=False)
        list(segments)
        vad_speech_end_ms(np.zeros(TARGET_RATE, dtype=np.float32))  # carga el VAD (~1-5 s la primera vez)

    async def transcribe(self, pcm16: bytes, sample_rate: int = TARGET_RATE) -> str:
        return await self._transcribe(pcm16, sample_rate, partial=False)

    async def transcribe_partial(self, pcm16: bytes, sample_rate: int = TARGET_RATE) -> str:
        """Como `transcribe`, con los tokens acotados a la duración (ver `partial_token_limit`)."""
        return await self._transcribe(pcm16, sample_rate, partial=True)

    async def _transcribe(self, pcm16: bytes, sample_rate: int, partial: bool) -> str:
        audio = pcm16_to_float(pcm16, sample_rate)
        if audio.size < TARGET_RATE // 4:  # < 250 ms: nada útil
            return ""
        options = whisper_options(self.language, self.initial_prompt)
        if partial:
            options["max_new_tokens"] = partial_token_limit(audio.size / TARGET_RATE)

        def run() -> str:
            segments, _info = self.model.transcribe(audio, **options)
            return " ".join(s.text.strip() for s in segments).strip()

        return await asyncio.to_thread(run)

    async def speech_end_ms(self, pcm16: bytes, sample_rate: int = TARGET_RATE) -> int:
        """Fin de la última voz (ms) según el VAD Silero de faster-whisper, o NO_SPEECH."""
        audio = pcm16_to_float(pcm16, sample_rate)
        return await asyncio.to_thread(vad_speech_end_ms, audio)


def vad_speech_end_ms(audio: np.ndarray) -> int:
    """Final del último tramo de voz (ms, resolución de 32 ms) o NO_SPEECH.

    Mismo VAD (Silero) y umbral que `vad_filter=True` al transcribir, pero sin los 400 ms de
    relleno (`speech_pad_ms`) que añade a cada tramo, y cerrando un tramo tras 100 ms de silencio
    en vez de 2 s (con 2 s, el audio de una pregunta acaba siempre "hablando"): se quiere el
    instante en que se dejó de hablar. Tarda ~5 ms por pregunta y corre en paralelo con la
    transcripción."""
    from faster_whisper.vad import VadOptions, get_speech_timestamps

    if audio.size < 512:  # menos de una ventana del VAD
        return NO_SPEECH
    chunks = get_speech_timestamps(audio, VadOptions(speech_pad_ms=0, min_silence_duration_ms=100))
    return round(chunks[-1]["end"] * 1000 / TARGET_RATE) if chunks else NO_SPEECH


def whisper_options(language: str | None, initial_prompt: str | None) -> dict:
    """Parámetros de faster-whisper del servidor (también los usan los bancos de pruebas)."""
    return dict(
        language=language,
        beam_size=1,
        temperature=0.0,  # sin reintentos con más temperatura: ~1 s menos y no mejoran el texto
        vad_filter=True,
        condition_on_previous_text=False,
        initial_prompt=initial_prompt,
    )


def build_stt(backend: str, model_size: str, language: str | None,
              initial_prompt: str | None = None, device: str = "auto",
              compute_type: str | None = None) -> STT:
    if backend == "mock":
        return MockSTT()
    if backend == "faster-whisper":
        return FasterWhisperSTT(model_size, language, initial_prompt, device, compute_type)
    raise ValueError(f"STT desconocido: {backend!r} (usa mock | faster-whisper)")
