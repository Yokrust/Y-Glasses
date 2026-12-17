"""Formateo de respuestas para el prisma de 640×360: pocas líneas, sin markdown."""

from __future__ import annotations

import re
import textwrap

_BULLET = re.compile(r"^\s*(?:[-*•]|\d+[.)])\s+", re.MULTILINE)
_MARKDOWN = re.compile(r"[*_`#>]+")
_SPACES = re.compile(r"\s+")


def clean(text: str) -> str:
    """Quita viñetas y marcas de markdown y colapsa espacios/saltos de línea."""
    text = _BULLET.sub("", text)
    text = _MARKDOWN.sub("", text)
    return _SPACES.sub(" ", text).strip()


def format_for_hud(text: str, max_lines: int = 3, width: int = 34) -> list[str]:
    """Devuelve como mucho `max_lines` líneas de `width` caracteres; si sobra, termina en '…'."""
    cleaned = clean(text)
    if not cleaned:
        return []
    lines = textwrap.wrap(cleaned, width=width, break_on_hyphens=False)
    if len(lines) <= max_lines:
        return lines
    lines = lines[:max_lines]
    last = lines[-1][: width - 1].rstrip(" ,;:.")
    lines[-1] = last + "…"
    return lines
