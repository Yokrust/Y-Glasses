"""Aplicación FastAPI: WebSocket /ws para las gafas y simulador web en /."""

from __future__ import annotations

import hmac
import json
import logging
from contextlib import asynccontextmanager
from pathlib import Path

from fastapi import FastAPI, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse

from . import __version__
from .config import Settings
from .session import Session
from .stt import STT, build_stt
from .vlm import VLM, build_vlm

log = logging.getLogger("yglass")
STATIC = Path(__file__).parent / "static"


def create_app(settings: Settings | None = None, stt: STT | None = None, vlm: VLM | None = None) -> FastAPI:
    settings = settings or Settings.from_env()

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        app.state.stt = stt or build_stt(settings.stt_backend, settings.whisper_model, settings.stt_language)
        app.state.vlm = vlm or await build_vlm(
            settings.vlm_backend,
            ollama_url=settings.ollama_url,
            ollama_model=settings.ollama_model,
            gemini_model=settings.gemini_model,
            gemini_api_key=settings.gemini_api_key,
            gemini_thinking=settings.gemini_thinking,
        )
        log.info("Listo · STT=%s · VLM=%s (visión=%s)", app.state.stt.name, app.state.vlm.name, app.state.vlm.vision)
        yield

    app = FastAPI(title="Y-Glasses server", version=__version__, lifespan=lifespan)

    @app.get("/")
    async def simulator() -> FileResponse:
        return FileResponse(STATIC / "sim.html")

    @app.get("/health")
    async def health() -> dict:
        return {
            "ok": True,
            "version": __version__,
            "stt": app.state.stt.name,
            "vlm": app.state.vlm.name,
            "vision": app.state.vlm.vision,
        }

    @app.websocket("/ws")
    async def ws_endpoint(ws: WebSocket, token: str | None = None) -> None:
        if settings.auth_token and not hmac.compare_digest(token or "", settings.auth_token):
            await ws.close(code=1008)
            return
        await ws.accept()
        session = Session(ws.send_json, ws.app.state.stt, ws.app.state.vlm, settings)
        log.info("[%s] conectado desde %s", session.id, ws.client)
        await session.send(session.ready_message())
        try:
            while True:
                msg = await ws.receive()
                if msg["type"] == "websocket.disconnect":
                    break
                if msg.get("bytes") is not None:
                    await session.on_binary(msg["bytes"])
                elif msg.get("text") is not None:
                    try:
                        data = json.loads(msg["text"])
                        if not isinstance(data, dict):
                            raise ValueError("se esperaba un objeto JSON")
                    except ValueError as exc:
                        await session.error("bad_message", f"JSON inválido: {exc}")
                        continue
                    await session.on_json(data)
        except WebSocketDisconnect:
            pass
        finally:
            session.cancel()
            log.info("[%s] desconectado", session.id)

    return app


def load_dotenv(path: Path) -> None:
    """Carga KEY=VALOR de un .env sin pisar variables ya definidas en el entorno."""
    import os

    if not path.is_file():
        return
    for raw in path.read_text().splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        value = value.strip().strip('"').strip("'")
        if value:
            os.environ.setdefault(key.strip(), value)


def main() -> None:
    """Punto de entrada: `uv run yglass-server` (lee HOST/PORT de YGLASS_HOST / YGLASS_PORT)."""
    import os

    import uvicorn

    load_dotenv(Path.cwd() / ".env")
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s: %(message)s")
    uvicorn.run(
        create_app(),
        host=os.environ.get("YGLASS_HOST", "127.0.0.1"),
        port=int(os.environ.get("YGLASS_PORT", "8000")),
        ws_max_size=4 * 1024 * 1024,
    )
