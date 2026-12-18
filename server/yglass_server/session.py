"""Estado y pipeline de una conexión (una gafa): audio → STT → VLM (+ última imagen) → HUD.

Además del ciclo pregunta → respuesta, `listen_start` admite dos opciones (ver docs/protocolo.md):
- `partial: true`: mientras llega el audio se transcribe cada ~0,8 s solo la ventana reciente
  (los últimos `window_ms`) y se envía `transcript_partial`. El audio puede durar lo que haga
  falta (teleprompter): la ventana es circular y no crece.
- `mode: "dictation"`: `listen_end` devuelve solo el `transcript` final, sin preguntar al VLM.

Log (INFO, campos `clave=valor` de logfmt.kv; formato en README → "Logs para medir"): una línea
por `listen_start`, `listen_end`, respuesta, dictado, transcripción vacía, fallo y escucha con
parciales (resumen); cada parcial va en DEBUG, o en INFO con YGLASS_LOG_PARTIALS.
"""

from __future__ import annotations

import asyncio
import logging
import time
import uuid
from collections import deque
from contextlib import aclosing
from dataclasses import dataclass
from typing import TYPE_CHECKING, Any, Awaitable, Callable

from .config import Settings
from .hud import clean, format_for_hud
from .logfmt import kv, stats_ms
from .stt import NO_SPEECH, STT, TARGET_RATE, detect_speech_end, transcribe_partial
from .vlm import VLM, system_prompt

if TYPE_CHECKING:
    from .telemetry import TelemetryHub

log = logging.getLogger(__name__)

KIND_JPEG = 0x01
KIND_PCM16 = 0x02
MAX_FRAME_BYTES = 2 * 1024 * 1024
MAX_AUDIO_SECONDS = 30

# Transcripción parcial (listen_start con partial=true).
PARTIAL_INTERVAL_MS = 800  # cada cuánto se transcribe la ventana reciente
PARTIAL_INTERVAL_RANGE = (200, 5_000)
PARTIAL_WINDOW_MS = 4_000  # cuánto audio reciente entra en cada parcial
PARTIAL_WINDOW_RANGE = (1_000, 15_000)
PARTIAL_MIN_AUDIO_MS = 500  # con menos audio en la ventana no merece la pena transcribir
MODES = ("ask", "dictation")

SendJson = Callable[[dict[str, Any]], Awaitable[None]]


@dataclass
class Frame:
    data: bytes
    received_at: float


class Session:
    def __init__(self, send: SendJson, stt: STT, vlm: VLM, settings: Settings,
                 telemetry: TelemetryHub | None = None) -> None:
        self.id = uuid.uuid4().hex[:8]
        self.telemetry = telemetry  # HUD de telemetría (telemetry.py); None = desactivado
        self._send_raw = send
        self._send_lock = asyncio.Lock()
        self.stt = stt
        self.vlm = vlm
        self.settings = settings
        self.max_lines = settings.hud_max_lines
        self.chars_per_line = settings.hud_chars_per_line
        self.frame: Frame | None = None
        self.listening = False
        self.sample_rate = TARGET_RATE
        self.audio = bytearray()
        self.task: asyncio.Task | None = None
        # Modo de la escucha en curso y transcripción parcial (ventana circular de audio reciente).
        self.mode = "ask"
        self.partial = False
        self.partial_interval_ms = PARTIAL_INTERVAL_MS
        self.partial_window_ms = PARTIAL_WINDOW_MS
        self.recent = bytearray()
        self.audio_total = 0  # bytes recibidos desde listen_start (también los que pasan de 30 s)
        self.partial_task: asyncio.Task | None = None
        self.partial_stt_ms: list[int] = []  # stt_ms de cada parcial de la escucha (para el resumen)
        self.partial_sent = 0
        # Memoria corta: últimas N preguntas y respuestas de esta conexión (solo texto).
        self.memory: deque[tuple[str, str]] = deque(maxlen=max(0, settings.memory_turns))
        self.memory_epoch = 0  # cambia con cada `reset`: una respuesta en vuelo no la repuebla

    async def send(self, msg: dict[str, Any]) -> None:
        async with self._send_lock:
            await self._send_raw(msg)

    async def error(self, code: str, message: str) -> None:
        await self.send({"type": "error", "code": code, "message": message})

    def ready_message(self) -> dict[str, Any]:
        return {
            "type": "ready",
            "session": self.id,
            "stt": self.stt.name,
            "vlm": self.vlm.name,
            "vision": self.vlm.vision,
            "hud": {"max_lines": self.max_lines, "chars_per_line": self.chars_per_line},
        } | ({"telemetry": True} if self.telemetry else {})

    # ---- mensajes entrantes ------------------------------------------------------------

    async def on_binary(self, data: bytes) -> None:
        if not data:
            return
        kind, payload = data[0], data[1:]
        if kind == KIND_JPEG:
            if len(payload) > MAX_FRAME_BYTES:
                await self.error("frame_too_large", f"Imagen de {len(payload)} bytes (máx. {MAX_FRAME_BYTES}).")
                return
            self.frame = Frame(payload, time.monotonic())
        elif kind == KIND_PCM16:
            if not self.listening:
                return  # audio fuera de listen_start/listen_end: se descarta
            limit = MAX_AUDIO_SECONDS * self.sample_rate * 2
            room = limit - len(self.audio)
            if room > 0:
                self.audio += payload[:room]
            self.audio_total += len(payload)
            if self.partial:
                self.recent += payload
                excess = len(self.recent) - self._ms_to_bytes(self.partial_window_ms)
                if excess > 0:
                    del self.recent[:excess + (excess % 2)]  # sin partir una muestra de 16 bit
        else:
            await self.error("bad_message", f"Tipo binario desconocido: 0x{kind:02x}")

    async def on_json(self, msg: dict[str, Any]) -> None:
        kind = msg.get("type")
        if kind == "hello":
            hud = msg.get("hud") or {}
            self.max_lines = _clamp(hud.get("max_lines"), 1, 8, self.max_lines)
            self.chars_per_line = _clamp(hud.get("chars_per_line"), 10, 80, self.chars_per_line)
            await self.send(self.ready_message())
        elif kind == "listen_start":
            self.cancel()
            self.audio.clear()
            self.recent.clear()
            self.audio_total = 0
            self.sample_rate = _clamp(msg.get("sample_rate"), 8_000, 48_000, TARGET_RATE)
            mode = msg.get("mode") or "ask"
            if mode not in MODES:
                await self.error("bad_message", f"Modo desconocido: {mode!r} (usa {' | '.join(MODES)}).")
                return
            self.mode = mode
            self.partial = msg.get("partial") is True
            self.partial_interval_ms = _clamp(msg.get("partial_interval_ms"), *PARTIAL_INTERVAL_RANGE,
                                              PARTIAL_INTERVAL_MS)
            self.partial_window_ms = _clamp(msg.get("window_ms"), *PARTIAL_WINDOW_RANGE, PARTIAL_WINDOW_MS)
            self.listening = True
            log.info("[%s] listen_start %s", self.id,
                     kv(mode=mode, partial=self.partial, sample_rate=self.sample_rate))
            if self.partial:
                self.partial_stt_ms, self.partial_sent = [], 0
                self.partial_task = asyncio.create_task(self._partial_loop())
        elif kind == "listen_end":
            if not self.listening:
                await self.error("bad_message", "listen_end sin listen_start.")
                return
            self.listening = False
            audio, self.audio = bytes(self.audio), bytearray()
            audio_ms = self._bytes_to_ms(self.audio_total)
            log.info("[%s] listen_end %s", self.id, kv(
                mode=self.mode, audio_ms=audio_ms,
                # Pasó de MAX_AUDIO_SECONDS: solo se transcribe lo que cabe.
                truncated=True if self.audio_total > len(audio) else None))
            self._stop_partial("listen_end")
            if self.mode == "dictation":
                self._start(self._dictate(audio, audio_ms))
            else:
                self._start(self._run(audio=audio, audio_ms=audio_ms))
        elif kind == "ask":
            text = str(msg.get("text") or "").strip()
            if not text:
                await self.error("bad_message", "ask sin texto.")
                return
            self.cancel()
            self._start(self._run(text=text))
        elif kind == "cancel":
            self.cancel()
            self.listening = False
            self.audio.clear()
            self.recent.clear()
        elif kind == "reset":
            self.memory.clear()
            self.memory_epoch += 1
        elif kind == "ping":
            await self.send({"type": "pong"})
        elif kind == "telemetry_ack":
            # Alerta vista. Sin telemetría o con un id desconocido (ya expulsado del historial),
            # no hace nada: no es un error del cliente.
            if self.telemetry:
                await self.telemetry.ack(str(msg.get("id") or ""))
        else:
            await self.error("bad_message", f"Tipo de mensaje desconocido: {kind!r}")

    # ---- pipeline ----------------------------------------------------------------------

    def _start(self, coro: Awaitable[None]) -> None:
        self.task = asyncio.create_task(coro)

    def cancel(self) -> None:
        if self.task and not self.task.done():
            self.task.cancel()
        self.task = None
        self._stop_partial()

    def _stop_partial(self, end: str = "cancel") -> None:
        if self.partial_task:
            self._log_partial_summary(end)
            if not self.partial_task.done():
                self.partial_task.cancel()
        self.partial_task = None
        self.partial = False
        self.recent.clear()

    def _ms_to_bytes(self, ms: int) -> int:
        return ms * self.sample_rate // 1000 * 2

    def _bytes_to_ms(self, n: int) -> int:
        return n * 1000 // (self.sample_rate * 2)

    def _log_partial_summary(self, end: str) -> None:
        """Una línea por escucha con parciales: cuántos se transcribieron y su stt_ms."""
        st = stats_ms(self.partial_stt_ms)
        log.info("[%s] parciales %s", self.id, kv(
            n=len(self.partial_stt_ms), sent=self.partial_sent,
            stt_ms_p50=st.get("p50"), stt_ms_p90=st.get("p90"), stt_ms_max=st.get("max"),
            audio_ms=self._bytes_to_ms(self.audio_total), interval_ms=self.partial_interval_ms,
            window_ms=self.partial_window_ms, end=end))
        self.partial_stt_ms, self.partial_sent = [], 0

    async def _speech_fields(self, vad: asyncio.Task[int | None] | None, audio: bytes) -> dict[str, Any]:
        """Campos del VAD para el log: fin de la voz y silencio que esperó el detector de las gafas."""
        end = await vad if vad else None
        if end is None:
            return {}
        if end == NO_SPEECH:
            return {"speech": False}
        return {"speech_end_ms": end, "trailing_silence_ms": max(0, self._bytes_to_ms(len(audio)) - end)}

    # ---- transcripción parcial y dictado ---------------------------------------------------

    async def _partial_loop(self) -> None:
        """Cada `partial_interval_ms`, transcribe la ventana reciente y envía `transcript_partial`.

        Nunca solapa dos transcripciones: si una tarda más que el intervalo, la siguiente empieza
        en cuanto acaba. Solo se envía si hay audio nuevo y el texto cambió."""
        loop = asyncio.get_running_loop()
        interval = self.partial_interval_ms / 1000
        seq = 0
        last_text: str | None = None
        last_total = 0
        next_at = loop.time() + interval
        try:
            while True:
                await asyncio.sleep(max(0.0, next_at - loop.time()))
                next_at = loop.time() + interval
                total = self.audio_total
                window = bytes(self.recent)
                if total == last_total or self._bytes_to_ms(len(window)) < PARTIAL_MIN_AUDIO_MS:
                    continue
                last_total = total
                t0 = time.perf_counter()
                text = await transcribe_partial(self.stt, window, self.sample_rate)
                stt_ms = round((time.perf_counter() - t0) * 1000)
                self.partial_stt_ms.append(stt_ms)
                if not text or text == last_text:
                    continue
                last_text = text
                seq += 1
                self.partial_sent += 1
                await self.send({
                    "type": "transcript_partial",
                    "text": text,
                    "seq": seq,
                    "audio_ms": self._bytes_to_ms(total),
                    "window_ms": self._bytes_to_ms(len(window)),
                    "stt_ms": stt_ms,
                })
                log.log(logging.INFO if self.settings.log_partials else logging.DEBUG,
                        "[%s] parcial %s", self.id, kv(seq=seq, stt_ms=stt_ms, audio_ms=self._bytes_to_ms(total),
                                                      window_ms=self._bytes_to_ms(len(window)), text=text))
        except asyncio.CancelledError:
            raise
        except Exception:  # un parcial fallido no debe tumbar la escucha
            log.exception("[%s] fallo en la transcripción parcial", self.id)

    async def _dictate(self, audio: bytes, audio_ms: int | None = None) -> None:
        """Modo dictado: solo STT. El `transcript` (aunque esté vacío) es la respuesta final."""
        vad = asyncio.create_task(detect_speech_end(self.stt, audio, self.sample_rate))
        try:
            t0 = time.perf_counter()
            text = await self.stt.transcribe(audio, self.sample_rate)
            stt_ms = round((time.perf_counter() - t0) * 1000)
            await self.send({"type": "transcript", "text": text, "final": True, "stt_ms": stt_ms})
            log.info("[%s] dictado (%d ms): %r %s", self.id, stt_ms, text,
                     kv(audio_ms=audio_ms, **await self._speech_fields(vad, audio)))
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            log.exception("[%s] fallo en el dictado: %s %s", self.id, exc.__class__.__name__,
                          kv(audio_ms=audio_ms))
            await self.error("backend_error", str(exc) or exc.__class__.__name__)
        finally:
            vad.cancel()

    def _fresh_frame(self) -> tuple[bytes | None, dict[str, Any]]:
        """La última foto si no es más vieja que `frame_max_age_s`, y sus datos para el log
        (tamaño y edad también si es vieja: así se ve por qué no se usó)."""
        frame = self.frame
        if frame is None:
            return None, {}
        age = time.monotonic() - frame.received_at
        info = {"frame_bytes": len(frame.data), "frame_age_ms": round(age * 1000)}
        return (frame.data if age <= self.settings.frame_max_age_s else None), info

    async def _run(self, *, audio: bytes | None = None, text: str | None = None,
                   audio_ms: int | None = None) -> None:
        t0 = time.perf_counter()
        ms = lambda: round((time.perf_counter() - t0) * 1000)  # noqa: E731
        timings: dict[str, int] = {}
        stage = "stt" if audio is not None else "vlm"
        used_image: bool | None = None
        frame_info: dict[str, Any] = {}
        vad = asyncio.create_task(detect_speech_end(self.stt, audio, self.sample_rate)) if audio else None
        try:
            if audio is not None:
                text = await self.stt.transcribe(audio, self.sample_rate)
                timings["stt_ms"] = ms()
                await self.send({"type": "transcript", "text": text})
                if not text:
                    await self.error("empty_transcript", "No se entendió el audio.")
                    log.info("[%s] empty_transcript %s", self.id, kv(
                        audio_ms=audio_ms, stt_ms=timings["stt_ms"], **await self._speech_fields(vad, audio)))
                    return

            stage = "vlm"
            image, frame_info = self._fresh_frame()
            used_image = bool(image) and self.vlm.vision
            system = system_prompt(self.max_lines, self.chars_per_line)
            question = text or ""
            history = list(self.memory)
            epoch = self.memory_epoch
            info: dict[str, Any] = {}
            parts: list[str] = []
            t_vlm = time.perf_counter()
            # aclosing: si se cancela la pregunta, el backend cierra su conexión al momento.
            async with aclosing(self.vlm.stream(question, image, system, history, info)) as stream:
                async for chunk in stream:
                    if not parts:
                        timings["vlm_first_token_ms"] = round((time.perf_counter() - t_vlm) * 1000)
                    parts.append(chunk)
                    await self.send({"type": "answer_delta", "text": chunk})
            timings["vlm_ms"] = round((time.perf_counter() - t_vlm) * 1000)

            full = "".join(parts)
            answer = clean(full)
            model = info.get("model") or self.vlm.model
            if answer and self.memory.maxlen and epoch == self.memory_epoch:
                self.memory.append((question, answer))
            timings["total_ms"] = ms()
            await self.send({
                "type": "answer",
                "text": answer,
                "lines": format_for_hud(full, self.max_lines, self.chars_per_line),
                "used_image": used_image,
                "model": model,
                "timings": timings,
            })
            # Los campos clave=valor van DESPUÉS de los timings: glass-bench-common.sh
            # (filtrar_respuestas) lee la línea hasta ahí y no se ve afectado.
            extra = kv(used_image=used_image, **frame_info, audio_ms=audio_ms,
                       **(await self._speech_fields(vad, audio or b"")))
            log.info("[%s] %r → %d ms · %s · memoria=%d %s %s", self.id, text, timings["total_ms"], model,
                     len(history), timings, extra)
        except asyncio.CancelledError:
            raise
        except Exception as exc:  # el error se reporta a las gafas; la conexión sigue viva
            log.exception("[%s] fallo en el pipeline: %s %s", self.id, exc.__class__.__name__, kv(
                stage=stage, text=text, audio_ms=audio_ms, used_image=used_image, **frame_info,
                elapsed_ms=ms(), **timings))
            await self.error("backend_error", str(exc) or exc.__class__.__name__)
        finally:
            if vad:
                vad.cancel()


def _clamp(value: Any, lo: int, hi: int, default: int) -> int:
    try:
        return max(lo, min(hi, int(value)))
    except (TypeError, ValueError):
        return default
