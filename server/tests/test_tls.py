"""TLS opcional: YGLASS_SSL_CERTFILE + YGLASS_SSL_KEYFILE → HTTPS y wss://."""

import json
import shutil
import socket
import ssl
import subprocess
import threading
import time

import httpx
import pytest
import uvicorn
from websockets.sync.client import connect

from yglass_server.app import create_app, ssl_options
from yglass_server.config import Settings
from yglass_server.stt import MockSTT
from yglass_server.vlm import MockVLM


def test_ssl_options_disabled_by_default():
    assert ssl_options({}) == {}
    assert ssl_options({"YGLASS_SSL_CERTFILE": "", "YGLASS_SSL_KEYFILE": " "}) == {}


def test_ssl_options_require_both_files(tmp_path):
    cert = tmp_path / "cert.pem"
    cert.write_text("x")
    with pytest.raises(SystemExit, match="a la vez"):
        ssl_options({"YGLASS_SSL_CERTFILE": str(cert)})
    with pytest.raises(SystemExit, match="no existe"):
        ssl_options({"YGLASS_SSL_CERTFILE": str(cert), "YGLASS_SSL_KEYFILE": str(tmp_path / "nada.pem")})


def _free_port() -> int:
    # Rango reservado para esta sesión de desarrollo (el 8000 lo usan otras).
    for port in range(8790, 8800):
        with socket.socket() as s:
            try:
                s.bind(("127.0.0.1", port))
                return port
            except OSError:
                continue
    pytest.skip("no hay puertos libres en 8790-8799")


@pytest.fixture
def self_signed(tmp_path):
    if not shutil.which("openssl"):
        pytest.skip("openssl no disponible")
    cert, key = tmp_path / "cert.pem", tmp_path / "key.pem"
    subprocess.run(
        ["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
         "-keyout", str(key), "-out", str(cert), "-subj", "/CN=yglass-test",
         "-addext", "subjectAltName=IP:127.0.0.1,DNS:localhost"],
        check=True, capture_output=True,
    )
    return cert, key


def test_wss_end_to_end(self_signed):
    cert, key = self_signed
    tls = ssl_options({"YGLASS_SSL_CERTFILE": str(cert), "YGLASS_SSL_KEYFILE": str(key)})
    port = _free_port()
    app = create_app(Settings(), stt=MockSTT(), vlm=MockVLM())
    server = uvicorn.Server(uvicorn.Config(app, host="127.0.0.1", port=port, log_level="warning", **tls))
    thread = threading.Thread(target=server.run, daemon=True)
    thread.start()
    try:
        for _ in range(100):
            if server.started:
                break
            time.sleep(0.05)
        assert server.started

        trust = ssl.create_default_context(cafile=str(cert))  # el cliente confía en el autofirmado
        assert httpx.get(f"https://127.0.0.1:{port}/health", verify=trust).json()["ok"] is True
        with connect(f"wss://127.0.0.1:{port}/ws", ssl=trust) as ws:
            assert json.loads(ws.recv())["type"] == "ready"
            ws.send(json.dumps({"type": "ask", "text": "hola"}))
            while (msg := json.loads(ws.recv()))["type"] != "answer":
                pass
            assert msg["model"] == "mock"

        # Sin confiar en el certificado, la conexión se rechaza.
        with pytest.raises(ssl.SSLError):
            with connect(f"wss://127.0.0.1:{port}/ws", ssl=ssl.create_default_context()):
                pass
    finally:
        server.should_exit = True
        thread.join(timeout=5)
