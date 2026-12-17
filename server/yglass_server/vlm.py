"""Backends de modelo de lenguaje + visión (VLM). Todos devuelven la respuesta en streaming."""

from __future__ import annotations

import asyncio
import base64
import json
import logging
from collections.abc import Sequence
from typing import Any, AsyncIterator, Protocol

import httpx

log = logging.getLogger(__name__)

SYSTEM_PROMPT = (
    "Eres el asistente de unas gafas inteligentes con una pantalla diminuta. "
    "La imagen adjunta, si la hay, es lo que el usuario está viendo ahora mismo. "
    "Responde en el idioma de la pregunta con UNA sola frase corta de máximo {words} palabras. "
    "Sin markdown, sin listas, sin saludos ni preámbulos, sin describir la imagen si no te lo piden: "
    "ve directo al dato útil. Si no puedes saberlo, dilo en pocas palabras."
)
MAX_ANSWER_TOKENS = 60  # tope duro: el HUD solo muestra ~3 líneas


def system_prompt(max_lines: int, chars_per_line: int) -> str:
    words = max(6, (max_lines * chars_per_line) // 7)
    return SYSTEM_PROMPT.format(words=words)


# Historial de la conversación: pares (pregunta, respuesta), del más antiguo al más reciente.
# Solo texto: la imagen que se envía es siempre la actual.
History = Sequence[tuple[str, str]]

# Códigos HTTP que indican saturación o un fallo pasajero del proveedor: merece la pena el fallback.
RETRYABLE_STATUS = frozenset({429, 500, 502, 503, 504})


class VLMError(RuntimeError):
    def __init__(self, message: str, status: int | None = None) -> None:
        super().__init__(message)
        self.status = status


class VLM(Protocol):
    name: str  # descripción legible (para `ready` y los logs)
    model: str  # identificador del modelo (para `answer.model`)
    vision: bool

    def stream(self, prompt: str, image_jpeg: bytes | None, system: str,
               history: History = (), info: dict[str, Any] | None = None) -> AsyncIterator[str]:
        """Genera la respuesta en trozos. Si `info` no es None, el backend puede anotar en
        `info["model"]` qué modelo respondió (lo hace `HedgedVLM`)."""
        ...


class MockVLM:
    """Respuesta determinista, para probar el pipeline sin modelos."""

    name = "mock"
    model = "mock"
    vision = True

    async def stream(self, prompt: str, image_jpeg: bytes | None, system: str,
                     history: History = (), info: dict[str, Any] | None = None) -> AsyncIterator[str]:
        seen = f"una imagen de {len(image_jpeg)} bytes" if image_jpeg else "sin imagen"
        if history:
            seen += f", memoria: {len(history)}"
        for word in f"Respuesta simulada ({seen}) a: {prompt}".split(" "):
            await asyncio.sleep(0)
            yield word + " "


class OllamaVLM:
    """Ollama local (/api/chat). Detecta si el modelo admite imágenes."""

    def __init__(self, url: str, model: str, client: httpx.AsyncClient | None = None) -> None:
        self.url = url.rstrip("/")
        self.model = model
        self.name = f"ollama:{model}"
        self.vision = False
        self.client = client or httpx.AsyncClient(timeout=httpx.Timeout(60.0, connect=5.0))

    async def check(self) -> None:
        """Comprueba que el modelo existe y si tiene la capacidad 'vision'."""
        r = await self.client.post(f"{self.url}/api/show", json={"model": self.model})
        if r.status_code != 200:
            raise VLMError(
                f"Ollama no tiene el modelo {self.model!r} (HTTP {r.status_code}). "
                f"Descárgalo con: ollama pull {self.model}"
            )
        caps = r.json().get("capabilities") or []
        self.vision = "vision" in caps
        if not self.vision:
            log.warning("El modelo %s no admite imágenes: se responderá solo con texto.", self.model)

    async def stream(self, prompt: str, image_jpeg: bytes | None, system: str,
                     history: History = (), info: dict[str, Any] | None = None) -> AsyncIterator[str]:
        messages: list[dict] = [{"role": "system", "content": system}]
        for question, answer in history:
            messages.append({"role": "user", "content": question})
            messages.append({"role": "assistant", "content": answer})
        user: dict = {"role": "user", "content": prompt}
        if image_jpeg and self.vision:
            user["images"] = [base64.b64encode(image_jpeg).decode()]
        messages.append(user)
        payload = {
            "model": self.model,
            "messages": messages,
            "stream": True,
            "keep_alive": "30m",
            "options": {"temperature": 0.2, "num_predict": MAX_ANSWER_TOKENS},
        }
        async with self.client.stream("POST", f"{self.url}/api/chat", json=payload) as r:
            if r.status_code != 200:
                body = (await r.aread()).decode(errors="replace")[:300]
                raise VLMError(f"Ollama HTTP {r.status_code}: {body}", status=r.status_code)
            async for line in r.aiter_lines():
                if not line.strip():
                    continue
                data = json.loads(line)
                if "error" in data:
                    raise VLMError(f"Ollama: {data['error']}")
                chunk = data.get("message", {}).get("content", "")
                if chunk:
                    yield chunk
                if data.get("done"):
                    break

    async def warmup(self) -> None:
        """Carga el modelo en memoria para que la primera pregunta no pague ese coste."""
        await self.client.post(
            f"{self.url}/api/chat",
            json={"model": self.model, "messages": [], "keep_alive": "30m"},
        )


class GeminiVLM:
    """Gemini API (REST, streaming SSE). Requiere YGLASS_GEMINI_API_KEY o GEMINI_API_KEY."""

    BASE = "https://generativelanguage.googleapis.com/v1beta/models"
    vision = True

    def __init__(self, model: str, api_key: str, thinking: str | None = "minimal",
                 client: httpx.AsyncClient | None = None) -> None:
        self.model = model
        self.name = f"gemini:{model}" + (f" (thinking={thinking})" if thinking else "")
        self.api_key = api_key
        self.thinking = thinking
        # Timeout corto: en el HUD, una respuesta que tarda >15 s ya no sirve.
        self.client = client or httpx.AsyncClient(timeout=httpx.Timeout(15.0, connect=5.0))

    async def stream(self, prompt: str, image_jpeg: bytes | None, system: str,
                     history: History = (), info: dict[str, Any] | None = None) -> AsyncIterator[str]:
        contents: list[dict] = []
        for question, answer in history:
            contents.append({"role": "user", "parts": [{"text": question}]})
            contents.append({"role": "model", "parts": [{"text": answer}]})
        parts: list[dict] = []
        if image_jpeg:
            parts.append(
                {"inline_data": {"mime_type": "image/jpeg", "data": base64.b64encode(image_jpeg).decode()}}
            )
        parts.append({"text": prompt})
        payload = {
            "systemInstruction": {"parts": [{"text": system}]},
            "contents": contents + [{"role": "user", "parts": parts}],
            "generationConfig": {"temperature": 0.2},
        }
        if self.thinking:
            # El razonamiento previo añade segundos de latencia; para el HUD lo dejamos al mínimo.
            payload["generationConfig"]["thinkingConfig"] = {"thinkingLevel": self.thinking}
        url = f"{self.BASE}/{self.model}:streamGenerateContent?alt=sse"
        headers = {"x-goog-api-key": self.api_key}
        async with self.client.stream("POST", url, json=payload, headers=headers) as r:
            if r.status_code != 200:
                body = (await r.aread()).decode(errors="replace")[:300]
                raise VLMError(f"Gemini HTTP {r.status_code}: {body}", status=r.status_code)
            async for line in r.aiter_lines():
                if not line.startswith("data:"):
                    continue
                data = json.loads(line[5:])
                for cand in data.get("candidates", []):
                    for part in cand.get("content", {}).get("parts", []):
                        if part.get("text") and not part.get("thought"):
                            yield part["text"]


def is_retryable(exc: BaseException) -> bool:
    """¿Es un fallo de saturación o de tiempo (429, 5xx, timeout, red) que justifica el fallback?"""
    if isinstance(exc, VLMError):
        return exc.status in RETRYABLE_STATUS
    return isinstance(exc, (httpx.TimeoutException, httpx.NetworkError, asyncio.TimeoutError))


_DONE = object()


class HedgedVLM:
    """Red de seguridad de latencia: primario + fallback "a la carrera".

    - Si el primario no emite el primer trozo en `hedge_ms`, se lanza el fallback en paralelo y
      gana el que empiece a emitir antes; el otro se cancela.
    - Si el primario falla antes de emitir con 429, 5xx, timeout o error de red, se pasa al
      fallback de inmediato (sin esperar a `hedge_ms`).
    - Una vez elegido un ganador no se cambia: un fallo a mitad de respuesta se propaga.
    - `hedge_ms <= 0` lanza los dos a la vez desde el principio.
    En `info["model"]` queda el modelo que respondió.
    """

    def __init__(self, primary: VLM, fallback: VLM, hedge_ms: float = 1200) -> None:
        self.primary = primary
        self.fallback = fallback
        self.hedge_s = max(0.0, hedge_ms / 1000)
        self.name = f"{primary.name} | fallback {fallback.name} a {hedge_ms:g} ms"
        self.model = primary.model
        self.vision = primary.vision

    async def stream(self, prompt: str, image_jpeg: bytes | None, system: str,
                     history: History = (), info: dict[str, Any] | None = None) -> AsyncIterator[str]:
        events: asyncio.Queue[tuple[VLM, object]] = asyncio.Queue()
        racers: dict[VLM, asyncio.Task] = {}

        async def run(vlm: VLM) -> None:
            try:
                async for chunk in vlm.stream(prompt, image_jpeg, system, history):
                    await events.put((vlm, chunk))
                await events.put((vlm, _DONE))
            except asyncio.CancelledError:
                raise
            except Exception as exc:  # se decide fuera qué hacer con el error
                await events.put((vlm, exc))

        def launch(vlm: VLM) -> None:
            if vlm not in racers:
                racers[vlm] = asyncio.create_task(run(vlm))

        try:
            launch(self.primary)
            if self.hedge_s == 0:
                launch(self.fallback)
            errors: dict[VLM, BaseException] = {}
            winner: VLM | None = None
            first: object = None
            loop = asyncio.get_running_loop()
            hedge_at = loop.time() + self.hedge_s
            # Fase 1: esperar al primer trozo (o fin) de alguno de los dos.
            while winner is None:
                timeout = None if self.fallback in racers else max(0.0, hedge_at - loop.time())
                try:
                    vlm, item = await asyncio.wait_for(events.get(), timeout)
                except asyncio.TimeoutError:
                    log.info("Primario sin respuesta en %d ms: se lanza el fallback %s",
                             self.hedge_s * 1000, self.fallback.name)
                    launch(self.fallback)
                    continue
                if isinstance(item, BaseException):
                    errors[vlm] = item
                    if vlm is self.primary and self.fallback not in racers:
                        if not is_retryable(item):
                            raise item
                        log.warning("Primario falló (%s): se pasa al fallback %s", item, self.fallback.name)
                        launch(self.fallback)
                    if len(errors) == len(racers):
                        raise errors.get(self.primary) or item
                    continue
                winner, first = vlm, item
            # Cancelar al perdedor y seguir solo con el ganador.
            for vlm, task in racers.items():
                if vlm is not winner:
                    task.cancel()
            if info is not None:
                info["model"] = winner.model
            if winner is self.fallback:
                log.info("Responde el fallback %s", winner.model)
            item = first
            while True:
                if item is _DONE:
                    return
                if isinstance(item, BaseException):
                    raise item
                yield item  # type: ignore[misc]
                vlm, item = await events.get()
                while vlm is not winner:  # restos del perdedor antes de cancelarse
                    vlm, item = await events.get()
        finally:
            for task in racers.values():
                task.cancel()
            if racers:
                await asyncio.gather(*racers.values(), return_exceptions=True)


async def build_vlm(backend: str, *, ollama_url: str, ollama_model: str,
                    gemini_model: str, gemini_api_key: str | None,
                    gemini_thinking: str | None = "minimal",
                    gemini_fallback_model: str | None = None, hedge_ms: float = 1200) -> VLM:
    if backend == "mock":
        return MockVLM()
    if backend == "ollama":
        vlm = OllamaVLM(ollama_url, ollama_model)
        await vlm.check()
        await vlm.warmup()
        return vlm
    if backend == "gemini":
        if not gemini_api_key:
            raise VLMError("Falta YGLASS_GEMINI_API_KEY (o GEMINI_API_KEY) para usar Gemini.")
        primary = GeminiVLM(gemini_model, gemini_api_key, gemini_thinking)
        if not gemini_fallback_model or gemini_fallback_model == gemini_model:
            return primary
        # Cliente HTTP propio: que la saturación de uno no bloquee las conexiones del otro.
        fallback = GeminiVLM(gemini_fallback_model, gemini_api_key, gemini_thinking)
        return HedgedVLM(primary, fallback, hedge_ms)
    raise ValueError(f"VLM desconocido: {backend!r} (usa mock | ollama | gemini)")
