"""Backends de modelo de lenguaje + visión (VLM). Todos devuelven la respuesta en streaming."""

from __future__ import annotations

import asyncio
import base64
import json
import logging
from typing import AsyncIterator, Protocol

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


class VLMError(RuntimeError):
    pass


class VLM(Protocol):
    name: str
    vision: bool

    def stream(self, prompt: str, image_jpeg: bytes | None, system: str) -> AsyncIterator[str]: ...


class MockVLM:
    """Respuesta determinista, para probar el pipeline sin modelos."""

    name = "mock"
    vision = True

    async def stream(self, prompt: str, image_jpeg: bytes | None, system: str) -> AsyncIterator[str]:
        seen = f"una imagen de {len(image_jpeg)} bytes" if image_jpeg else "sin imagen"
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

    async def stream(self, prompt: str, image_jpeg: bytes | None, system: str) -> AsyncIterator[str]:
        user: dict = {"role": "user", "content": prompt}
        if image_jpeg and self.vision:
            user["images"] = [base64.b64encode(image_jpeg).decode()]
        payload = {
            "model": self.model,
            "messages": [{"role": "system", "content": system}, user],
            "stream": True,
            "keep_alive": "30m",
            "options": {"temperature": 0.2, "num_predict": MAX_ANSWER_TOKENS},
        }
        async with self.client.stream("POST", f"{self.url}/api/chat", json=payload) as r:
            if r.status_code != 200:
                body = (await r.aread()).decode(errors="replace")[:300]
                raise VLMError(f"Ollama HTTP {r.status_code}: {body}")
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

    async def stream(self, prompt: str, image_jpeg: bytes | None, system: str) -> AsyncIterator[str]:
        parts: list[dict] = []
        if image_jpeg:
            parts.append(
                {"inline_data": {"mime_type": "image/jpeg", "data": base64.b64encode(image_jpeg).decode()}}
            )
        parts.append({"text": prompt})
        payload = {
            "systemInstruction": {"parts": [{"text": system}]},
            "contents": [{"role": "user", "parts": parts}],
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
                raise VLMError(f"Gemini HTTP {r.status_code}: {body}")
            async for line in r.aiter_lines():
                if not line.startswith("data:"):
                    continue
                data = json.loads(line[5:])
                for cand in data.get("candidates", []):
                    for part in cand.get("content", {}).get("parts", []):
                        if part.get("text") and not part.get("thought"):
                            yield part["text"]


async def build_vlm(backend: str, *, ollama_url: str, ollama_model: str,
                    gemini_model: str, gemini_api_key: str | None,
                    gemini_thinking: str | None = "minimal") -> VLM:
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
        return GeminiVLM(gemini_model, gemini_api_key, gemini_thinking)
    raise ValueError(f"VLM desconocido: {backend!r} (usa mock | ollama | gemini)")
