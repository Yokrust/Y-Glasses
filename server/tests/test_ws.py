import asyncio
import json

import httpx
import pytest
from fastapi.testclient import TestClient
from starlette.websockets import WebSocketDisconnect

from yglass_server.app import create_app
from yglass_server.config import Settings
from yglass_server.session import KIND_JPEG, KIND_PCM16
from yglass_server.stt import MockSTT, pcm16_to_float
from yglass_server.vlm import MockVLM, OllamaVLM

FAKE_JPEG = b"\xff\xd8\xff\xe0" + b"\x00" * 100
ONE_SECOND_SILENCE = b"\x00\x00" * 16_000


def make_client(**overrides) -> TestClient:
    settings = Settings(**overrides)
    return TestClient(create_app(settings, stt=MockSTT("¿Qué es esto?"), vlm=MockVLM()))


def receive_until(ws, kind: str) -> tuple[list[dict], dict]:
    seen = []
    while True:
        msg = ws.receive_json()
        seen.append(msg)
        if msg["type"] in (kind, "error"):
            return seen, msg


def test_ready_on_connect():
    with make_client() as client, client.websocket_connect("/ws") as ws:
        ready = ws.receive_json()
        assert ready["type"] == "ready"
        assert ready["stt"] == "mock" and ready["vlm"] == "mock"
        assert ready["hud"] == {"max_lines": 3, "chars_per_line": 34}


def test_voice_query_with_image():
    with make_client() as client, client.websocket_connect("/ws") as ws:
        ws.receive_json()  # ready
        ws.send_text(json.dumps({"type": "listen_start", "sample_rate": 16000}))
        ws.send_bytes(bytes([KIND_PCM16]) + ONE_SECOND_SILENCE)
        ws.send_bytes(bytes([KIND_JPEG]) + FAKE_JPEG)
        ws.send_text(json.dumps({"type": "listen_end"}))

        seen, answer = receive_until(ws, "answer")
        types = [m["type"] for m in seen]
        assert types[0] == "transcript" and seen[0]["text"] == "¿Qué es esto?"
        assert "answer_delta" in types
        assert answer["type"] == "answer"
        assert answer["used_image"] is True
        assert f"{len(FAKE_JPEG)} bytes" in answer["text"]
        assert 1 <= len(answer["lines"]) <= 3
        assert {"stt_ms", "vlm_first_token_ms", "vlm_ms", "total_ms"} <= answer["timings"].keys()


def test_text_query_without_image():
    with make_client() as client, client.websocket_connect("/ws") as ws:
        ws.receive_json()
        ws.send_text(json.dumps({"type": "ask", "text": "hola"}))
        _, answer = receive_until(ws, "answer")
        assert answer["used_image"] is False
        assert "sin imagen" in answer["text"]
        assert "stt_ms" not in answer["timings"]


def test_stale_frame_is_ignored():
    with make_client(frame_max_age_s=0) as client, client.websocket_connect("/ws") as ws:
        ws.receive_json()
        ws.send_bytes(bytes([KIND_JPEG]) + FAKE_JPEG)
        ws.send_text(json.dumps({"type": "ask", "text": "hola"}))
        _, answer = receive_until(ws, "answer")
        assert answer["used_image"] is False


def test_empty_audio_reports_error():
    with make_client() as client, client.websocket_connect("/ws") as ws:
        ws.receive_json()
        ws.send_text(json.dumps({"type": "listen_start"}))
        ws.send_text(json.dumps({"type": "listen_end"}))
        _, msg = receive_until(ws, "answer")
        assert msg == {"type": "error", "code": "empty_transcript", "message": "No se entendió el audio."}


def test_hello_adjusts_hud():
    with make_client() as client, client.websocket_connect("/ws") as ws:
        ws.receive_json()
        ws.send_text(json.dumps({"type": "hello", "hud": {"max_lines": 2, "chars_per_line": 20}}))
        assert ws.receive_json()["hud"] == {"max_lines": 2, "chars_per_line": 20}
        ws.send_text(json.dumps({"type": "ask", "text": "una pregunta bastante larga para cortar"}))
        _, answer = receive_until(ws, "answer")
        assert len(answer["lines"]) <= 2 and all(len(line) <= 20 for line in answer["lines"])


def test_bad_messages_keep_connection_alive():
    with make_client() as client, client.websocket_connect("/ws") as ws:
        ws.receive_json()
        ws.send_text("no es json")
        assert ws.receive_json()["code"] == "bad_message"
        ws.send_bytes(b"\x09abc")
        assert ws.receive_json()["code"] == "bad_message"
        ws.send_text(json.dumps({"type": "ping"}))
        assert ws.receive_json() == {"type": "pong"}


def test_token_required():
    with make_client(auth_token="secreto") as client:
        with pytest.raises(WebSocketDisconnect):
            with client.websocket_connect("/ws?token=malo") as ws:
                ws.receive_json()
        with client.websocket_connect("/ws?token=secreto") as ws:
            assert ws.receive_json()["type"] == "ready"


def test_health():
    with make_client() as client:
        assert client.get("/health").json()["ok"] is True
        assert "Simulador" in client.get("/").text


def test_pcm_resampling():
    audio = pcm16_to_float(b"\x00\x40" * 48_000, sample_rate=48_000)
    assert audio.size == 16_000
    assert abs(float(audio[0]) - 0.5) < 1e-3


def test_ollama_streaming_parser():
    asyncio.run(_ollama_streaming_parser())


async def _ollama_streaming_parser():
    lines = [
        {"message": {"content": "Es un "}, "done": False},
        {"message": {"content": "tornillo."}, "done": False},
        {"message": {"content": ""}, "done": True},
    ]
    seen_payload = {}

    def handler(request: httpx.Request) -> httpx.Response:
        if request.url.path == "/api/show":
            return httpx.Response(200, json={"capabilities": ["completion", "vision"]})
        seen_payload.update(json.loads(request.content))
        return httpx.Response(200, text="\n".join(json.dumps(x) for x in lines))

    client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    vlm = OllamaVLM("http://ollama", "gemma3:4b", client=client)
    await vlm.check()
    assert vlm.vision is True
    chunks = [c async for c in vlm.stream("¿qué es?", FAKE_JPEG, "sys")]
    assert "".join(chunks) == "Es un tornillo."
    assert seen_payload["messages"][1]["images"]  # la imagen se envió en base64


def test_gemini_streaming_parser():
    asyncio.run(_gemini_streaming_parser())


async def _gemini_streaming_parser():
    from yglass_server.vlm import GeminiVLM

    events = [
        {"candidates": [{"content": {"parts": [{"text": "pensando…", "thought": True}]}}]},
        {"candidates": [{"content": {"parts": [{"text": "Es una "}]}}]},
        {"candidates": [{"content": {"parts": [{"text": "cebra."}]}}]},
    ]
    seen = {}

    def handler(request: httpx.Request) -> httpx.Response:
        seen["body"] = json.loads(request.content)
        seen["key"] = request.headers.get("x-goog-api-key")
        return httpx.Response(200, text="".join(f"data: {json.dumps(e)}\r\n\r\n" for e in events))

    client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    vlm = GeminiVLM("gemini-test", "clave", thinking="minimal", client=client)
    chunks = [c async for c in vlm.stream("¿qué es?", FAKE_JPEG, "sys")]
    assert "".join(chunks) == "Es una cebra."  # los 'thought' no llegan al HUD
    assert seen["key"] == "clave"
    assert seen["body"]["generationConfig"]["thinkingConfig"] == {"thinkingLevel": "minimal"}
    assert seen["body"]["contents"][0]["parts"][0]["inline_data"]["mime_type"] == "image/jpeg"
