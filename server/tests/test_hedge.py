"""HedgedVLM: primario + fallback con VLM falsos de retardos controlados."""

import asyncio
import json
import time
from contextlib import aclosing

import httpx
import pytest
from fastapi.testclient import TestClient

from yglass_server.app import create_app
from yglass_server.config import Settings
from yglass_server.stt import MockSTT
from yglass_server.vlm import GeminiVLM, HedgedVLM, VLMError, build_vlm, is_retryable


class FakeVLM:
    """VLM falso: espera `first_delay` s, emite `chunks` (con `gap` s entre ellos) o lanza `error`."""

    vision = True

    def __init__(self, model: str, first_delay: float = 0.0, chunks=("Hola ", "mundo."),
                 gap: float = 0.0, error: BaseException | None = None) -> None:
        self.model = model
        self.name = f"fake:{model}"
        self.first_delay = first_delay
        self.chunks = chunks
        self.gap = gap
        self.error = error
        self.started = 0
        self.cancelled = 0
        self.finished = 0

    async def stream(self, prompt, image_jpeg, system, history=(), info=None):
        self.started += 1
        try:
            await asyncio.sleep(self.first_delay)
            if self.error:
                raise self.error
            for i, chunk in enumerate(self.chunks):
                if i:
                    await asyncio.sleep(self.gap)
                yield f"{chunk}"
            self.finished += 1
        except asyncio.CancelledError:
            self.cancelled += 1
            raise


async def collect(vlm, **kw):
    info: dict = {}
    t0 = time.perf_counter()
    async with aclosing(vlm.stream("¿qué es?", None, "sys", (), info)) as stream:
        text = "".join([c async for c in stream])
    return text, info.get("model"), time.perf_counter() - t0


def run(coro):
    return asyncio.run(coro)


def test_fast_primary_never_launches_fallback():
    async def go():
        primary, fallback = FakeVLM("a", 0.01), FakeVLM("b", 0.0)
        text, model, _ = await collect(HedgedVLM(primary, fallback, hedge_ms=200))
        assert (text, model) == ("Hola mundo.", "a")
        assert fallback.started == 0
    run(go())


def test_slow_primary_loses_to_fallback_and_is_cancelled():
    async def go():
        primary, fallback = FakeVLM("a", 1.0), FakeVLM("b", 0.02, chunks=("Rápido.",))
        text, model, elapsed = await collect(HedgedVLM(primary, fallback, hedge_ms=50))
        assert (text, model) == ("Rápido.", "b")
        assert elapsed < 0.5  # ~50 ms de hedge + 20 ms del fallback, no el segundo del primario
        assert primary.cancelled == 1 and primary.finished == 0
    run(go())


def test_slow_primary_still_wins_if_it_starts_first():
    async def go():
        primary, fallback = FakeVLM("a", 0.1), FakeVLM("b", 1.0)
        text, model, _ = await collect(HedgedVLM(primary, fallback, hedge_ms=50))
        assert (text, model) == ("Hola mundo.", "a")
        assert fallback.started == 1 and fallback.cancelled == 1
    run(go())


def test_winner_keeps_streaming_after_loser_is_cancelled():
    async def go():
        primary = FakeVLM("a", 0.08, chunks=("uno ", "dos ", "tres"), gap=0.05)
        fallback = FakeVLM("b", 1.0)
        text, model, _ = await collect(HedgedVLM(primary, fallback, hedge_ms=20))
        assert (text, model) == ("uno dos tres", "a")
    run(go())


@pytest.mark.parametrize("error", [
    VLMError("Gemini HTTP 503: overloaded", status=503),
    VLMError("Gemini HTTP 429: quota", status=429),
    httpx.ReadTimeout("timeout"),
    httpx.ConnectError("sin red"),
])
def test_retryable_error_switches_to_fallback_immediately(error):
    async def go():
        primary, fallback = FakeVLM("a", 0.01, error=error), FakeVLM("b", 0.0, chunks=("Plan B.",))
        text, model, elapsed = await collect(HedgedVLM(primary, fallback, hedge_ms=5000))
        assert (text, model) == ("Plan B.", "b")
        assert elapsed < 1.0  # no espera a los 5 s del hedge
    run(go())


def test_non_retryable_error_is_raised_without_fallback():
    async def go():
        primary = FakeVLM("a", 0.0, error=VLMError("Gemini HTTP 400: bad request", status=400))
        fallback = FakeVLM("b")
        with pytest.raises(VLMError, match="400"):
            await collect(HedgedVLM(primary, fallback, hedge_ms=5000))
        assert fallback.started == 0
    run(go())


def test_both_failing_raises_primary_error():
    async def go():
        primary = FakeVLM("a", 0.0, error=VLMError("primario 503", status=503))
        fallback = FakeVLM("b", 0.0, error=VLMError("fallback 503", status=503))
        with pytest.raises(VLMError, match="primario"):
            await collect(HedgedVLM(primary, fallback, hedge_ms=5000))
    run(go())


def test_fallback_error_while_primary_still_running_waits_for_primary():
    async def go():
        primary = FakeVLM("a", 0.15)
        fallback = FakeVLM("b", 0.0, error=VLMError("fallback 503", status=503))
        text, model, _ = await collect(HedgedVLM(primary, fallback, hedge_ms=20))
        assert (text, model) == ("Hola mundo.", "a")
    run(go())


def test_hedge_zero_races_both_from_the_start():
    async def go():
        primary, fallback = FakeVLM("a", 0.2), FakeVLM("b", 0.01)
        text, model, _ = await collect(HedgedVLM(primary, fallback, hedge_ms=0))
        assert model == "b" and primary.started == 1 and primary.cancelled == 1
    run(go())


def test_closing_the_stream_cancels_both_backends():
    async def go():
        primary = FakeVLM("a", 0.0, chunks=("uno ", "dos"), gap=1.0)
        fallback = FakeVLM("b", 5.0)
        vlm = HedgedVLM(primary, fallback, hedge_ms=0)
        async with aclosing(vlm.stream("q", None, "sys")) as stream:
            assert await anext(stream) == "uno "
        assert primary.cancelled == 1 and fallback.cancelled == 1
    run(go())


def test_is_retryable():
    assert is_retryable(VLMError("x", status=503))
    assert is_retryable(VLMError("x", status=429))
    assert is_retryable(httpx.ReadTimeout("t"))
    assert not is_retryable(VLMError("x", status=400))
    assert not is_retryable(VLMError("x"))
    assert not is_retryable(ValueError("x"))


def test_gemini_http_error_carries_status():
    async def go():
        client = httpx.AsyncClient(transport=httpx.MockTransport(
            lambda r: httpx.Response(503, json={"error": {"message": "overloaded"}})))
        vlm = GeminiVLM("gemini-test", "clave", client=client)
        with pytest.raises(VLMError) as exc_info:
            await collect(vlm)
        assert exc_info.value.status == 503 and is_retryable(exc_info.value)
    run(go())


def test_build_vlm_without_fallback_is_unchanged():
    async def go():
        kw = dict(ollama_url="", ollama_model="", gemini_model="g-lite", gemini_api_key="k")
        assert isinstance(await build_vlm("gemini", **kw), GeminiVLM)
        assert isinstance(await build_vlm("gemini", gemini_fallback_model="g-lite", **kw), GeminiVLM)
        hedged = await build_vlm("gemini", gemini_fallback_model="g-other", hedge_ms=800, **kw)
        assert isinstance(hedged, HedgedVLM)
        assert (hedged.primary.model, hedged.fallback.model, hedged.hedge_s) == ("g-lite", "g-other", 0.8)
    run(go())


def test_settings_from_env(monkeypatch):
    monkeypatch.setenv("YGLASS_GEMINI_FALLBACK_MODEL", "gemini-3.5-flash-lite")
    monkeypatch.setenv("YGLASS_VLM_HEDGE_MS", "900")
    s = Settings.from_env()
    assert (s.gemini_fallback_model, s.vlm_hedge_ms) == ("gemini-3.5-flash-lite", 900)
    monkeypatch.delenv("YGLASS_GEMINI_FALLBACK_MODEL")
    monkeypatch.delenv("YGLASS_VLM_HEDGE_MS")
    s = Settings.from_env()
    assert (s.gemini_fallback_model, s.vlm_hedge_ms) == (None, 1200)


def test_answer_reports_model_over_websocket():
    vlm = HedgedVLM(FakeVLM("lento", 2.0), FakeVLM("rapido", 0.0, chunks=("Una taza.",)), hedge_ms=30)
    with TestClient(create_app(Settings(), stt=MockSTT(), vlm=vlm)) as client:
        with client.websocket_connect("/ws") as ws:
            ws.receive_json()  # ready
            ws.send_text(json.dumps({"type": "ask", "text": "¿qué es?"}))
            while (msg := ws.receive_json())["type"] != "answer":
                assert msg["type"] == "answer_delta"
            assert msg["model"] == "rapido" and msg["text"] == "Una taza."
