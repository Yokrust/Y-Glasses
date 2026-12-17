"""Memoria corta por sesión: historial de texto hacia el VLM, `reset` y olvido al desconectar."""

import asyncio
import json

import httpx
from fastapi.testclient import TestClient

from yglass_server.app import create_app
from yglass_server.config import Settings
from yglass_server.session import KIND_JPEG
from yglass_server.stt import MockSTT
from yglass_server.vlm import GeminiVLM, OllamaVLM

FAKE_JPEG = b"\xff\xd8\xff\xe0" + b"\x00" * 100


class RecordingVLM:
    """Responde 'R<n>' y guarda el historial y la imagen que recibió en cada llamada."""

    name = model = "rec"
    vision = True

    def __init__(self, delay: float = 0.0) -> None:
        self.calls: list[dict] = []
        self.delay = delay

    async def stream(self, prompt, image_jpeg, system, history=(), info=None):
        self.calls.append({"prompt": prompt, "history": list(history), "image": image_jpeg})
        await asyncio.sleep(self.delay)
        yield f"R{len(self.calls)}"


def client_with(vlm, **overrides) -> TestClient:
    return TestClient(create_app(Settings(**overrides), stt=MockSTT(), vlm=vlm))


def ask(ws, text: str) -> dict:
    ws.send_text(json.dumps({"type": "ask", "text": text}))
    while (msg := ws.receive_json())["type"] not in ("answer", "error"):
        pass
    return msg


def test_history_is_passed_and_capped():
    vlm = RecordingVLM()
    with client_with(vlm, memory_turns=2) as client, client.websocket_connect("/ws") as ws:
        ws.receive_json()
        for q in ("q1", "q2", "q3", "q4"):
            assert ask(ws, q)["model"] == "rec"
    assert [c["history"] for c in vlm.calls] == [
        [],
        [("q1", "R1")],
        [("q1", "R1"), ("q2", "R2")],
        [("q2", "R2"), ("q3", "R3")],  # solo las 2 últimas
    ]


def test_default_is_three_turns():
    vlm = RecordingVLM()
    with client_with(vlm) as client, client.websocket_connect("/ws") as ws:
        ws.receive_json()
        for q in ("a", "b", "c", "d", "e"):
            ask(ws, q)
    assert len(vlm.calls[-1]["history"]) == 3


def test_reset_clears_memory():
    vlm = RecordingVLM()
    with client_with(vlm) as client, client.websocket_connect("/ws") as ws:
        ws.receive_json()
        ask(ws, "q1")
        ask(ws, "q2")
        ws.send_text(json.dumps({"type": "reset"}))
        ask(ws, "q3")
        ask(ws, "q4")
    assert vlm.calls[2]["history"] == []
    assert vlm.calls[3]["history"] == [("q3", "R3")]


def test_reset_during_a_question_is_not_undone_by_its_answer():
    vlm = RecordingVLM(delay=0.2)
    with client_with(vlm) as client, client.websocket_connect("/ws") as ws:
        ws.receive_json()
        ask(ws, "q1")
        ws.send_text(json.dumps({"type": "ask", "text": "q2"}))
        ws.send_text(json.dumps({"type": "reset"}))  # llega mientras q2 está en vuelo
        while ws.receive_json()["type"] != "answer":
            pass
        ask(ws, "q3")
    assert vlm.calls[2]["history"] == []


def test_memory_is_lost_when_the_websocket_closes():
    vlm = RecordingVLM()
    with client_with(vlm) as client:
        with client.websocket_connect("/ws") as ws:
            ws.receive_json()
            ask(ws, "q1")
        with client.websocket_connect("/ws") as ws:
            ws.receive_json()
            ask(ws, "q2")
    assert vlm.calls[1]["history"] == []


def test_memory_disabled_with_zero_turns():
    vlm = RecordingVLM()
    with client_with(vlm, memory_turns=0) as client, client.websocket_connect("/ws") as ws:
        ws.receive_json()
        ask(ws, "q1")
        ask(ws, "q2")
    assert vlm.calls[1]["history"] == []


def test_only_current_image_is_sent():
    vlm = RecordingVLM()
    with client_with(vlm) as client, client.websocket_connect("/ws") as ws:
        ws.receive_json()
        ws.send_bytes(bytes([KIND_JPEG]) + FAKE_JPEG)
        ask(ws, "q1")
        ask(ws, "q2")
    assert vlm.calls[1]["image"] == FAKE_JPEG  # la imagen viaja aparte del historial
    assert vlm.calls[1]["history"] == [("q1", "R1")]  # solo texto


def test_gemini_payload_with_history():
    async def go():
        seen = {}

        def handler(request: httpx.Request) -> httpx.Response:
            seen["body"] = json.loads(request.content)
            event = {"candidates": [{"content": {"parts": [{"text": "Rojo."}]}}]}
            return httpx.Response(200, text=f"data: {json.dumps(event)}\r\n\r\n")

        vlm = GeminiVLM("g", "k", client=httpx.AsyncClient(transport=httpx.MockTransport(handler)))
        history = [("¿Qué es esto?", "Una manzana."), ("¿Es fruta?", "Sí.")]
        out = "".join([c async for c in vlm.stream("¿De qué color?", FAKE_JPEG, "sys", history)])
        assert out == "Rojo."
        contents = seen["body"]["contents"]
        assert [c["role"] for c in contents] == ["user", "model", "user", "model", "user"]
        assert contents[0]["parts"] == [{"text": "¿Qué es esto?"}]
        assert contents[1]["parts"] == [{"text": "Una manzana."}]
        assert "inline_data" in contents[-1]["parts"][0]  # imagen solo en el último turno
        assert contents[-1]["parts"][-1] == {"text": "¿De qué color?"}
        assert not any("inline_data" in p for c in contents[:-1] for p in c["parts"])

    asyncio.run(go())


def test_ollama_payload_with_history():
    async def go():
        seen = {}

        def handler(request: httpx.Request) -> httpx.Response:
            seen["body"] = json.loads(request.content)
            return httpx.Response(200, text=json.dumps({"message": {"content": "Rojo."}, "done": True}))

        vlm = OllamaVLM("http://ollama", "gemma3:4b",
                        client=httpx.AsyncClient(transport=httpx.MockTransport(handler)))
        vlm.vision = True
        history = [("¿Qué es esto?", "Una manzana.")]
        out = "".join([c async for c in vlm.stream("¿De qué color?", FAKE_JPEG, "sys", history)])
        assert out == "Rojo."
        msgs = seen["body"]["messages"]
        assert [m["role"] for m in msgs] == ["system", "user", "assistant", "user"]
        assert msgs[1]["content"] == "¿Qué es esto?" and msgs[2]["content"] == "Una manzana."
        assert "images" in msgs[3] and not any("images" in m for m in msgs[:3])

    asyncio.run(go())
