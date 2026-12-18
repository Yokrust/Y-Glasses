"""Aplicación FastAPI: WebSocket /ws para las gafas y simulador web en /."""

from __future__ import annotations

import asyncio
import hmac
import json
import logging
from collections.abc import Mapping
from contextlib import asynccontextmanager, suppress
from dataclasses import asdict
from pathlib import Path

from fastapi import FastAPI, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse

from . import __version__
from .config import Settings
from .inventory import create_router as inventory_router
from .logfmt import configure_logging
from .paths import default_inventory_db
from .session import Session
from .stt import STT, build_stt
from .telemetry import ClientFactory, TelemetryHub, build_telemetry
from .teleprompter import router as scripts_router
from .teleprompter import scripts_dir
from .vlm import VLM, build_vlm

log = logging.getLogger("yglass")
STATIC = Path(__file__).parent / "static"


def create_app(
    settings: Settings | None = None,
    stt: STT | None = None,
    vlm: VLM | None = None,
    telemetry: TelemetryHub | None = None,
    mqtt_client_factory: ClientFactory | None = None,
) -> FastAPI:
    """`telemetry` / `mqtt_client_factory`: solo para tests (hub propio, broker MQTT falso)."""
    settings = settings or Settings.from_env()

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        app.state.stt = stt or build_stt(
            settings.stt_backend, settings.whisper_model, settings.stt_language, settings.whisper_prompt,
            settings.whisper_device, settings.whisper_compute_type,
        )
        app.state.vlm = vlm or await build_vlm(
            settings.vlm_backend,
            ollama_url=settings.ollama_url,
            ollama_model=settings.ollama_model,
            gemini_model=settings.gemini_model,
            gemini_api_key=settings.gemini_api_key,
            gemini_thinking=settings.gemini_thinking,
            gemini_fallback_model=settings.gemini_fallback_model,
            hedge_ms=settings.vlm_hedge_ms,
        )
        # Telemetría MQTT (telemetry.py): sin YGLASS_MQTT_URL, hub = None y nada cambia.
        app.state.telemetry, bridge = build_telemetry(settings, telemetry, mqtt_client_factory)
        bridge_task = asyncio.create_task(bridge.run()) if bridge else None
        log.info("Listo · STT=%s · VLM=%s (visión=%s)", app.state.stt.name, app.state.vlm.name, app.state.vlm.vision)
        yield
        if bridge_task:
            bridge_task.cancel()
            with suppress(asyncio.CancelledError):
                await bridge_task
        if app.state.telemetry:
            await app.state.telemetry.close()

    app = FastAPI(title="Y-Glasses server", version=__version__, lifespan=lifespan)
    app.include_router(scripts_router(settings))  # guiones del teleprompter: /api/scripts
    app.include_router(inventory_router(settings))  # /api/inventory (inventory.py)

    @app.get("/")
    async def simulator() -> FileResponse:
        return FileResponse(STATIC / "sim.html")

    @app.get("/health")
    async def health() -> dict:
        body = {
            "ok": True,
            "version": __version__,
            "stt": app.state.stt.name,
            "vlm": app.state.vlm.name,
            "vision": app.state.vlm.vision,
        }
        if app.state.telemetry:
            body["telemetry"] = asdict(app.state.telemetry.status)
        return body

    @app.websocket("/ws")
    async def ws_endpoint(ws: WebSocket, token: str | None = None) -> None:
        if settings.auth_token and not hmac.compare_digest(token or "", settings.auth_token):
            await ws.close(code=1008)
            return
        await ws.accept()
        hub = ws.app.state.telemetry
        session = Session(ws.send_json, ws.app.state.stt, ws.app.state.vlm, settings, telemetry=hub)
        log.info("[%s] conectado desde %s", session.id, ws.client)
        await session.send(session.ready_message())
        detach = hub.attach(session.send) if hub else None
        try:
            if hub:
                await session.send(hub.snapshot_message())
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
            if detach:
                detach()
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


def ssl_options(env: Mapping[str, str]) -> dict[str, str]:
    """Opciones TLS para uvicorn a partir de YGLASS_SSL_CERTFILE / YGLASS_SSL_KEYFILE.

    Sin ninguna de las dos → {} (HTTP y ws:// como siempre). Con las dos → HTTPS y wss://.
    Con solo una, o con un archivo que no existe, se aborta: mejor no arrancar que servir en
    claro creyendo que va cifrado."""
    cert = (env.get("YGLASS_SSL_CERTFILE") or "").strip()
    key = (env.get("YGLASS_SSL_KEYFILE") or "").strip()
    if not cert and not key:
        return {}
    if not (cert and key):
        raise SystemExit("TLS: hay que definir YGLASS_SSL_CERTFILE y YGLASS_SSL_KEYFILE a la vez.")
    for path in (cert, key):
        if not Path(path).expanduser().is_file():
            raise SystemExit(f"TLS: no existe el archivo {path}")
    return {"ssl_certfile": str(Path(cert).expanduser()), "ssl_keyfile": str(Path(key).expanduser())}


def main() -> None:
    """Punto de entrada: `uv run yglass-server` (lee HOST/PORT de YGLASS_HOST / YGLASS_PORT)."""
    import os

    import uvicorn

    load_dotenv(Path.cwd() / ".env")
    level = configure_logging(os.environ)  # YGLASS_LOG_LEVEL (por defecto INFO)
    inventory = ("PostgreSQL" if (os.environ.get("YGLASS_DATABASE_URL") or "").strip()
                 else (os.environ.get("YGLASS_INVENTORY_DB") or "").strip() or default_inventory_db())
    log.info("Log %s · guiones en %s · inventario en %s", logging.getLevelName(level), scripts_dir(), inventory)
    tls = ssl_options(os.environ)
    if tls:
        log.info("TLS activado: HTTPS y wss:// con %s", tls["ssl_certfile"])
    uvicorn.run(
        create_app(),
        host=os.environ.get("YGLASS_HOST", "127.0.0.1"),
        port=int(os.environ.get("YGLASS_PORT", "8000")),
        ws_max_size=4 * 1024 * 1024,
        # uvicorn (accesos, arranque) sigue el nivel, pero sin bajar de INFO, como las bibliotecas.
        log_level=logging.getLevelName(max(level, logging.INFO)).lower(),
        **tls,
    )
