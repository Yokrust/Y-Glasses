"""Líneas de log para medir en las pruebas en hardware (C6–C8 de docs/plan-pruebas-hardware.md)."""

import asyncio
import json
import logging
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from yglass_server.app import create_app
from yglass_server.config import Settings
from yglass_server.logfmt import FORMAT, configure_logging, kv, parse_level, stats_ms
from yglass_server.session import KIND_JPEG, KIND_PCM16
from yglass_server.stt import NO_SPEECH, MockSTT, detect_speech_end
from yglass_server.vlm import MockVLM

FAKE_JPEG = b"\xff\xd8\xff\xe0" + b"\x00" * 100
ONE_SECOND = b"\x01\x00" * 16_000
BENCH_COMMON = Path(__file__).resolve().parents[2] / "glass" / "tools" / "glass-bench-common.sh"


class VadSTT(MockSTT):
    """MockSTT con un VAD falso que dice que la voz acabó en `end_ms`."""

    def __init__(self, text: str = "¿Qué es esto?", end_ms: int = 600) -> None:
        super().__init__(text)
        self.end_ms = end_ms

    async def speech_end_ms(self, pcm16: bytes, sample_rate: int = 16_000) -> int:
        return self.end_ms


class FailingVLM(MockVLM):
    async def stream(self, *args, **kwargs):
        raise RuntimeError("se cayó el modelo")
        yield  # pragma: no cover


@pytest.fixture
def logs(caplog):
    caplog.set_level(logging.INFO, logger="yglass_server")
    return caplog


def client(stt=None, vlm=None, **settings) -> TestClient:
    return TestClient(create_app(Settings(**settings), stt=stt or MockSTT("¿Qué es esto?"), vlm=vlm or MockVLM()))


def wait_line(caplog, pattern: str, timeout: float = 3.0) -> str:
    """Espera a que aparezca una línea que case con `pattern` (las de respuesta se escriben
    justo después de enviar `answer`, en otro hilo)."""
    fmt = logging.Formatter(FORMAT)
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        for record in list(caplog.records):
            # La línea tal cual la escribe el servidor, sin la traza de las excepciones.
            record.message, record.asctime = record.getMessage(), fmt.formatTime(record)
            line = fmt.formatMessage(record)
            if re.search(pattern, line):
                return line
        time.sleep(0.02)
    raise AssertionError(f"no apareció {pattern!r} en el log:\n{caplog.text}")


def receive_until(ws, *kinds: str) -> dict:
    while (msg := ws.receive_json())["type"] not in kinds:
        pass
    return msg


def ask_by_voice(ws, *, audio: bytes = ONE_SECOND, frame: bool = True, **start) -> dict:
    ws.receive_json()  # ready
    if frame:
        ws.send_bytes(bytes([KIND_JPEG]) + FAKE_JPEG)
    ws.send_text(json.dumps({"type": "listen_start", "sample_rate": 16000} | start))
    if audio:
        ws.send_bytes(bytes([KIND_PCM16]) + audio)
    ws.send_text(json.dumps({"type": "listen_end"}))
    return receive_until(ws, "answer", "error")


# ---- C6: línea de respuesta, transcripción vacía y fallos ------------------------------------


def test_voice_answer_line_has_image_and_audio_fields(logs):
    with client() as c, c.websocket_connect("/ws") as ws:
        assert ask_by_voice(ws)["type"] == "answer"
        line = wait_line(logs, r" → \d+ ms · ")
    assert re.search(r"\] listen_start mode='ask' partial=false sample_rate=16000$",
                     wait_line(logs, r"listen_start"))
    assert re.search(r"\] listen_end mode='ask' audio_ms=1000$", wait_line(logs, r"listen_end"))
    # Prefijo de siempre (lo leen los scripts) y después los campos nuevos.
    assert re.search(r" INFO yglass_server\.session: \[[0-9a-f]{8}\] '¿Qué es esto\?' → \d+ ms · mock · "
                     r"memoria=0 \{'stt_ms': \d+, .*'total_ms': \d+\} ", line)
    assert re.search(rf" used_image=true frame_bytes={len(FAKE_JPEG)} frame_age_ms=\d+ audio_ms=1000$", line)
    assert "speech_end_ms" not in line  # MockSTT no tiene VAD


def test_text_answer_without_frame_omits_fields(logs):
    with client() as c, c.websocket_connect("/ws") as ws:
        ws.receive_json()
        ws.send_text(json.dumps({"type": "ask", "text": "hola"}))
        receive_until(ws, "answer")
        line = wait_line(logs, r" → \d+ ms · ")
    assert line.endswith("} used_image=false")


def test_stale_frame_is_logged_with_its_age(logs):
    with client(frame_max_age_s=0.0) as c, c.websocket_connect("/ws") as ws:
        assert ask_by_voice(ws)["used_image"] is False
        line = wait_line(logs, r" → \d+ ms · ")
    assert re.search(rf"used_image=false frame_bytes={len(FAKE_JPEG)} frame_age_ms=\d+ audio_ms=1000$", line)


def test_vad_fields_measure_trailing_silence(logs):
    with client(stt=VadSTT(end_ms=600)) as c, c.websocket_connect("/ws") as ws:
        ask_by_voice(ws)
        line = wait_line(logs, r" → \d+ ms · ")
    assert line.endswith("audio_ms=1000 speech_end_ms=600 trailing_silence_ms=400")


def test_empty_transcript_is_logged(logs):
    with client(stt=VadSTT(text="", end_ms=NO_SPEECH)) as c, c.websocket_connect("/ws") as ws:
        assert ask_by_voice(ws, frame=False)["code"] == "empty_transcript"
        line = wait_line(logs, r"empty_transcript")
    assert re.search(r"\] empty_transcript audio_ms=1000 stt_ms=\d+ speech=false$", line)


def test_empty_audio_is_logged_as_empty_transcript(logs):
    with client() as c, c.websocket_connect("/ws") as ws:
        assert ask_by_voice(ws, audio=b"", frame=False)["code"] == "empty_transcript"
        line = wait_line(logs, r"empty_transcript")
    assert re.search(r"\] empty_transcript audio_ms=0 stt_ms=\d+$", line)


def test_pipeline_failure_is_logged_with_context(logs):
    with client(vlm=FailingVLM()) as c, c.websocket_connect("/ws") as ws:
        assert ask_by_voice(ws)["code"] == "backend_error"
        line = wait_line(logs, r"fallo en el pipeline")
    assert re.search(r" ERROR yglass_server\.session: \[[0-9a-f]{8}\] fallo en el pipeline: RuntimeError "
                     r"stage='vlm' text='¿Qué es esto\?' audio_ms=1000 used_image=true "
                     rf"frame_bytes={len(FAKE_JPEG)} frame_age_ms=\d+ elapsed_ms=\d+ stt_ms=\d+$", line)


def test_dictation_line_keeps_prefix_and_adds_fields(logs):
    with client(stt=VadSTT("Hola mundo", end_ms=700)) as c, c.websocket_connect("/ws") as ws:
        ws.receive_json()
        ws.send_text(json.dumps({"type": "listen_start", "mode": "dictation"}))
        ws.send_bytes(bytes([KIND_PCM16]) + ONE_SECOND)
        ws.send_text(json.dumps({"type": "listen_end"}))
        assert receive_until(ws, "transcript")["text"] == "Hola mundo"
        line = wait_line(logs, r"\] dictado \(")
    assert re.search(r"\] dictado \(\d+ ms\): 'Hola mundo' audio_ms=1000 speech_end_ms=700 "
                     r"trailing_silence_ms=300$", line)


def test_answer_line_still_parsed_by_bench_scripts(logs):
    """La línea ampliada sigue siendo legible para filtrar_respuestas (glass-bench-common.sh)."""
    if not BENCH_COMMON.is_file() or not shutil.which("bash"):
        pytest.skip("sin glass/tools/glass-bench-common.sh o sin bash")
    with client(stt=VadSTT()) as c, c.websocket_connect("/ws") as ws:
        ask_by_voice(ws)
        line = wait_line(logs, r" → \d+ ms · ")
    out = subprocess.run(["bash", "-c", f'source "{BENCH_COMMON}" && filtrar_respuestas'],
                         input=line + "\n", capture_output=True, text=True, check=True).stdout
    if not out and sys.platform != "darwin":
        pytest.skip("el awk de este sistema no entiende el parser (los scripts son para macOS)")
    hora, sesion, total, stt, primero, vlm, modelo, memoria, texto = out.rstrip("\n").split("\x1f")
    assert re.fullmatch(r"\d{4}-\d\d-\d\d \d\d:\d\d:\d\d,\d{3}", hora)
    assert re.fullmatch(r"[0-9a-f]{8}", sesion)
    assert all(re.fullmatch(r"\d+", v) for v in (total, stt, primero, vlm))
    assert (modelo, memoria, texto) == ("mock", "0", "¿Qué es esto?")


# ---- C7 y C8: escuchas con parciales ----------------------------------------------------------


def stream_with_partials(ws, seconds: int = 2) -> None:
    ws.receive_json()
    ws.send_text(json.dumps({"type": "listen_start", "partial": True, "partial_interval_ms": 200,
                             "window_ms": 1000, "mode": "dictation"}))
    for _ in range(seconds * 10):
        ws.send_bytes(bytes([KIND_PCM16]) + ONE_SECOND[:3200])  # 100 ms
        time.sleep(0.03)
    time.sleep(0.4)
    ws.send_text(json.dumps({"type": "listen_end"}))
    receive_until(ws, "transcript")


class CountingSTT(MockSTT):
    def __init__(self) -> None:
        super().__init__()
        self.n = 0

    async def transcribe(self, pcm16: bytes, sample_rate: int = 16_000) -> str:
        self.n += 1
        return f"texto {self.n}" if pcm16 else ""


def test_partial_summary_line(logs):
    with client(stt=CountingSTT()) as c, c.websocket_connect("/ws") as ws:
        stream_with_partials(ws)
    line = wait_line(logs, r"\] parciales ")
    m = re.search(r"\] parciales n=(\d+) sent=(\d+) stt_ms_p50=\d+ stt_ms_p90=\d+ stt_ms_max=\d+ "
                  r"audio_ms=2000 interval_ms=200 window_ms=1000 end='listen_end'$", line)
    assert m and int(m[1]) >= 2 and int(m[2]) >= 2
    assert wait_line(logs, r"listen_start mode='dictation' partial=true")
    # Sin YGLASS_LOG_PARTIALS, cada parcial va en DEBUG.
    assert not any("] parcial seq=" in r.getMessage() for r in logs.records)


def test_partials_in_info_with_log_partials(logs):
    with client(stt=CountingSTT(), log_partials=True) as c, c.websocket_connect("/ws") as ws:
        stream_with_partials(ws)
    line = wait_line(logs, r"\] parcial seq=1 ")
    assert re.search(r" INFO .*\] parcial seq=1 stt_ms=\d+ audio_ms=\d+ window_ms=\d+ text='texto \d+'$", line)


def test_partial_summary_on_disconnect(logs):
    with client(stt=CountingSTT()) as c, c.websocket_connect("/ws") as ws:
        ws.receive_json()
        ws.send_text(json.dumps({"type": "listen_start", "partial": True}))
        ws.send_bytes(bytes([KIND_PCM16]) + ONE_SECOND[:3200])
    assert re.search(r"\] parciales n=0 sent=0 audio_ms=100 .* end='cancel'$", wait_line(logs, r"\] parciales "))


# ---- C8: nivel, YGLASS_LOG_PARTIALS y utilidades ---------------------------------------------


def test_parse_level():
    assert parse_level({}) == (logging.INFO, None)
    assert parse_level({"YGLASS_LOG_LEVEL": "debug"}) == (logging.DEBUG, None)
    assert parse_level({"YGLASS_LOG_LEVEL": " warn "}) == (logging.WARNING, None)
    level, warning = parse_level({"YGLASS_LOG_LEVEL": "verbose"})
    assert level == logging.INFO and "no es válido" in warning


def test_configure_logging_only_lowers_own_loggers():
    own = logging.getLogger("yglass_server")
    before = own.level
    try:
        assert configure_logging({"YGLASS_LOG_LEVEL": "DEBUG"}) == logging.DEBUG
        assert own.level == logging.DEBUG
        assert logging.getLogger("yglass").level == logging.DEBUG
        assert logging.getLogger("httpcore").getEffectiveLevel() >= logging.INFO
    finally:
        own.setLevel(before)
        logging.getLogger("yglass").setLevel(logging.NOTSET)


def test_log_partials_setting(monkeypatch):
    assert Settings.from_env().log_partials is False
    for value in ("1", "true", "sí"):
        monkeypatch.setenv("YGLASS_LOG_PARTIALS", value)
        assert Settings.from_env().log_partials is True
    monkeypatch.setenv("YGLASS_LOG_PARTIALS", "0")
    assert Settings.from_env().log_partials is False


def test_kv_and_stats():
    assert kv(a=1, b=True, c=None, d="x y") == "a=1 b=true d='x y'"
    assert stats_ms([]) == {}
    assert stats_ms([300, 100, 200]) == {"p50": 200, "p90": 300, "max": 300}
    assert stats_ms(range(1, 11)) == {"p50": 6, "p90": 9, "max": 10}  # mediana 5,5 → 6


def test_detect_speech_end_without_vad_or_failing():
    class Broken(MockSTT):
        async def speech_end_ms(self, pcm16, sample_rate=16_000):
            raise RuntimeError("sin onnxruntime")

    run = asyncio.run
    assert run(detect_speech_end(MockSTT(), ONE_SECOND)) is None
    assert run(detect_speech_end(Broken(), ONE_SECOND)) is None
    assert run(detect_speech_end(VadSTT(end_ms=10), b"")) is None
    assert run(detect_speech_end(VadSTT(end_ms=10), ONE_SECOND)) == 10
