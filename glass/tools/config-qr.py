#!/usr/bin/env -S uv run --quiet --script
# /// script
# requires-python = ">=3.10"
# dependencies = ["qrcode[pil]>=8"]
# ///
"""Genera el QR de configuración de Y-Glasses para un servidor (y token opcional).

Formato (el que entiende `YGlassesConfig` en glass/scanner):

    yglasses://config?server=<URL ws:// o wss://, codificada>[&token=<token, codificado>]

Uso (desde glass/):

    tools/config-qr.py ws://192.168.1.50:8000/ws
    tools/config-qr.py wss://glass.example.com/ws --token abc123 -o mi-servidor.png

Escribe el PNG (por defecto `config-qr.png`) y pinta el QR en la terminal. En las gafas:
tap con dos dedos (modo escaneo), mirar el QR y tap para usar el servidor.
"""

from __future__ import annotations

import argparse
import sys
from urllib.parse import quote, urlsplit

import qrcode
from qrcode.constants import ERROR_CORRECT_M

SCHEME = "yglasses://config"


def config_uri(server: str, token: str | None) -> str:
    uri = f"{SCHEME}?server={quote(server, safe='')}"
    if token:
        uri += f"&token={quote(token, safe='')}"
    return uri


def check_server(server: str, token: str | None) -> None:
    parts = urlsplit(server)
    if parts.scheme not in ("ws", "wss") or not parts.hostname:
        sys.exit(f"error: el servidor debe ser una URL ws:// o wss:// con host (recibido: {server!r})")
    if token and "token=" in parts.query:
        sys.exit("error: el token va en --token o dentro de la URL, no en los dos")


def main() -> None:
    p = argparse.ArgumentParser(description="QR de configuración del servidor para Y-Glasses")
    p.add_argument("server", help="URL del WebSocket, p. ej. ws://192.168.1.50:8000/ws")
    p.add_argument("--token", help="token de acceso (se añade como ?token=)")
    p.add_argument("-o", "--output", default="config-qr.png", help="PNG de salida (por defecto: config-qr.png)")
    p.add_argument("--no-terminal", action="store_true", help="no pintar el QR en la terminal")
    a = p.parse_args()

    server = a.server.strip()
    token = a.token.strip() if a.token else None
    check_server(server, token)
    uri = config_uri(server, token)

    # Corrección M (15 %): de sobra para una pantalla o un papel, y QR más pequeños que con Q/H.
    qr = qrcode.QRCode(error_correction=ERROR_CORRECT_M, box_size=10, border=4)
    qr.add_data(uri)
    qr.make(fit=True)
    qr.make_image(fill_color="black", back_color="white").save(a.output)

    if not a.no_terminal:
        # invert=True: en una terminal de fondo oscuro sale como un QR normal (módulos oscuros sobre claro).
        qr.print_ascii(invert=True)
    shown = uri if not token else uri.replace(quote(token, safe=""), "••••")
    print(f"contenido: {shown}")
    print(f"versión {qr.version} ({qr.modules_count}×{qr.modules_count} módulos) → {a.output}")


if __name__ == "__main__":
    main()
