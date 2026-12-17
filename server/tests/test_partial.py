"""Transcripción parcial (`listen_start` con `partial`) y modo dictado (`mode: "dictation"`)."""

import json
import time

from fastapi.testclient import TestClient

from yglass_server.app import create_app
from yglass_server.config import Settings
from yglass_server.session import KIND_PCM16, MAX_AUDIO_SECONDS
from yglass_server.stt import MockSTT

CHUNK_100MS = b"\x01\x00" * 1_600  # 100 ms a 16 kHz, no silencio (el mock no mira el contenido)


class LengthSTT:
    """STT falso: devuelve un texto distinto según cuánto audio recibe y guarda cada longitud."""

    name = "len"

    def __init__(self, constant: str | None = None, delay: float = 0.0) -> None:
        self.calls: list[int] = []
        self.constant = constant
        self.delay = delay

    async def transcribe(self, pcm16: bytes, sample_rate: int = 16_000) -> str:
        import asyncio

        self.calls.append(len(pcm16))
        if self.delay:
            await asyncio.sleep(self.delay)
        if not pcm16:
            return ""
        return self.constant or f"llamada {len(self.calls)}: {len(pcm16) * 1000 // (sample_rate * 2)} ms"


class ExplodingVLM:
    """En modo dictado no se debe preguntar al modelo."""

    name = model = "explota"
    vision = False

    async def stream(self, *args, **kwargs):
        raise AssertionError("el dictado no debe llamar al VLM")
        yield  # pragma: no cover


def client(stt, vlm=None) -> TestClient:
    return TestClient(create_app(Settings(), stt=stt, vlm=vlm or ExplodingVLM()))


def send_audio(ws, chunks: int, pace_s: float = 0.0) -> None:
    for _ in range(chunks):
        ws.send_bytes(bytes([KIND_PCM16]) + CHUNK_100MS)
        if pace_s:
            time.sleep(pace_s)


def drain_until_pong(ws) -> list[dict]:
    """Envía un ping y devuelve lo recibido antes del pong (el WebSocket conserva el orden)."""
    ws.send_text(json.dumps({"type": "ping"}))
    seen = []
    while (msg := ws.receive_json())["type"] != "pong":
        seen.append(msg)
    return seen


def test_partials_transcribe_only_the_recent_window():
    stt = LengthSTT()
    with client(stt) as c, c.websocket_connect("/ws") as ws:
        ws.receive_json()  # ready
        ws.send_text(json.dumps({"type": "listen_start", "partial": True, "partial_interval_ms": 200,
                                 "window_ms": 1000}))
        send_audio(ws, 30, pace_s=0.04)  # 3 s de audio en ~1,2 s
        time.sleep(0.5)
        partials = [m for m in drain_until_pong(ws) if m["type"] == "transcript_partial"]

    assert len(partials) >= 3
    assert [p["seq"] for p in partials] == list(range(1, len(partials) + 1))
    audio_ms = [p["audio_ms"] for p in partials]
    assert audio_ms == sorted(audio_ms) and audio_ms[-1] == 3000
    # Cada parcial ve como mucho 1 s de audio aunque ya haya llegado más: el coste no crece.
    assert all(p["window_ms"] <= 1000 for p in partials)
    assert max(stt.calls) <= 32_000
    assert all({"text", "stt_ms"} <= p.keys() for p in partials)


def test_partial_with_ask_mode_still_answers():
    stt = LengthSTT()
    with TestClient(create_app(Settings(), stt=stt, vlm=None)) as c, c.websocket_connect("/ws") as ws:
        ws.receive_json()
        ws.send_text(json.dumps({"type": "listen_start", "partial": True, "partial_interval_ms": 200}))
        send_audio(ws, 10, pace_s=0.05)
        time.sleep(0.4)
        ws.send_text(json.dumps({"type": "listen_end"}))
        kinds = []
        while (msg := ws.receive_json())["type"] not in ("answer", "error"):
            kinds.append(msg["type"])
        assert msg["type"] == "answer"
        assert "transcript_partial" in kinds and "transcript" in kinds
        # Tras listen_end no llegan más parciales.
        assert kinds.index("transcript") > max(i for i, k in enumerate(kinds) if k == "transcript_partial")
        # La transcripción final usa todo el audio (1 s), no solo la ventana.
        assert stt.calls[-1] == 32_000


def test_identical_partials_are_not_repeated():
    stt = LengthSTT(constant="hola")
    with client(stt) as c, c.websocket_connect("/ws") as ws:
        ws.receive_json()
        ws.send_text(json.dumps({"type": "listen_start", "partial": True, "partial_interval_ms": 200}))
        send_audio(ws, 15, pace_s=0.06)
        time.sleep(0.4)
        partials = [m for m in drain_until_pong(ws) if m["type"] == "transcript_partial"]
    assert len(stt.calls) >= 3
    assert [p["text"] for p in partials] == ["hola"]


def test_no_partials_without_new_audio_or_after_cancel():
    stt = LengthSTT()
    with client(stt) as c, c.websocket_connect("/ws") as ws:
        ws.receive_json()
        ws.send_text(json.dumps({"type": "listen_start", "partial": True, "partial_interval_ms": 200}))
        time.sleep(0.5)  # sin audio: nada que transcribir
        assert stt.calls == []
        send_audio(ws, 8)
        time.sleep(0.5)
        ws.send_text(json.dumps({"type": "cancel"}))
        drain_until_pong(ws)
        calls = len(stt.calls)
        send_audio(ws, 8)  # fuera de listen_start: se descarta
        time.sleep(0.5)
        assert [m for m in drain_until_pong(ws) if m["type"] == "transcript_partial"] == []
        assert len(stt.calls) == calls


def test_partial_audio_can_exceed_the_question_limit():
    """El teleprompter transmite sin parar: pasados los 30 s siguen llegando parciales."""
    stt = LengthSTT()
    with client(stt) as c, c.websocket_connect("/ws") as ws:
        ws.receive_json()
        ws.send_text(json.dumps({"type": "listen_start", "partial": True, "partial_interval_ms": 200,
                                 "mode": "dictation"}))
        seconds = MAX_AUDIO_SECONDS + 5
        send_audio(ws, seconds * 10)
        deadline = time.monotonic() + 5
        last = 0
        while last < seconds * 1000 and time.monotonic() < deadline:
            time.sleep(0.25)
            for m in drain_until_pong(ws):
                if m["type"] == "transcript_partial":
                    last = m["audio_ms"]
                    assert m["window_ms"] <= 4000
        assert last == seconds * 1000


def test_dictation_returns_final_transcript_without_vlm():
    with client(MockSTT("Dictado de prueba")) as c, c.websocket_connect("/ws") as ws:
        ws.receive_json()
        ws.send_text(json.dumps({"type": "listen_start", "mode": "dictation"}))
        send_audio(ws, 5)
        ws.send_text(json.dumps({"type": "listen_end"}))
        msg = ws.receive_json()
        assert msg["type"] == "transcript" and msg["text"] == "Dictado de prueba"
        assert msg["final"] is True and isinstance(msg["stt_ms"], int)
        assert drain_until_pong(ws) == []  # ni answer ni error después


def test_dictation_empty_audio_is_an_empty_transcript_not_an_error():
    with client(MockSTT()) as c, c.websocket_connect("/ws") as ws:
        ws.receive_json()
        ws.send_text(json.dumps({"type": "listen_start", "mode": "dictation"}))
        ws.send_text(json.dumps({"type": "listen_end"}))
        msg = ws.receive_json()
        assert (msg["type"], msg["text"], msg["final"]) == ("transcript", "", True)
        assert drain_until_pong(ws) == []


def test_ask_mode_is_still_the_default_after_dictation():
    with TestClient(create_app(Settings(), stt=MockSTT("hola"), vlm=None)) as c, c.websocket_connect("/ws") as ws:
        ws.receive_json()
        ws.send_text(json.dumps({"type": "listen_start", "mode": "dictation"}))
        send_audio(ws, 3)
        ws.send_text(json.dumps({"type": "listen_end"}))
        assert ws.receive_json()["final"] is True
        ws.send_text(json.dumps({"type": "listen_start"}))
        send_audio(ws, 3)
        ws.send_text(json.dumps({"type": "listen_end"}))
        transcript = ws.receive_json()
        assert transcript == {"type": "transcript", "text": "hola"}  # sin campos nuevos
        while (msg := ws.receive_json())["type"] == "answer_delta":
            pass
        assert msg["type"] == "answer"


def test_unknown_mode_is_rejected():
    with client(MockSTT()) as c, c.websocket_connect("/ws") as ws:
        ws.receive_json()
        ws.send_text(json.dumps({"type": "listen_start", "mode": "karaoke"}))
        msg = ws.receive_json()
        assert msg["type"] == "error" and msg["code"] == "bad_message"
        ws.send_text(json.dumps({"type": "listen_end"}))
        assert ws.receive_json()["code"] == "bad_message"  # no quedó escuchando


class PartialAwareSTT(LengthSTT):
    """Backend con `transcribe_partial` (como Whisper): se usa para los parciales, no para el final."""

    def __init__(self) -> None:
        super().__init__()
        self.partial_calls = 0

    async def transcribe_partial(self, pcm16: bytes, sample_rate: int = 16_000) -> str:
        self.partial_calls += 1
        return f"parcial {self.partial_calls}"


def test_backend_partial_method_is_used_for_partials_only():
    stt = PartialAwareSTT()
    with client(stt) as c, c.websocket_connect("/ws") as ws:
        ws.receive_json()
        ws.send_text(json.dumps({"type": "listen_start", "partial": True, "partial_interval_ms": 200,
                                 "mode": "dictation"}))
        send_audio(ws, 10, pace_s=0.05)
        time.sleep(0.4)
        ws.send_text(json.dumps({"type": "listen_end"}))
        while (msg := ws.receive_json())["type"] == "transcript_partial":
            assert msg["text"].startswith("parcial ")
        assert msg["type"] == "transcript" and msg["text"].startswith("llamada ")
    assert stt.partial_calls >= 1 and len(stt.calls) == 1  # el final, por `transcribe`


def test_partial_token_limit_grows_with_the_window():
    from yglass_server.stt import partial_token_limit

    assert partial_token_limit(4.0) == 58
    assert partial_token_limit(1.0) < partial_token_limit(4.0) < partial_token_limit(15.0) <= 448 - 224
