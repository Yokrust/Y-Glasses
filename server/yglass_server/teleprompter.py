"""Guiones del teleprompter: `GET /api/scripts` y `GET /api/scripts/{id}`.

Los guiones son archivos `.md` o `.txt` de una carpeta (`YGLASS_SCRIPTS_DIR`, por defecto
`scripts/` en `YGLASS_HOME` o el directorio de trabajo: `server/scripts/` desde `server/`). Se leen en cada petición: basta con copiar un archivo para que aparezca.

- `.md`: el primer `# Título` es el título; el resto de encabezados son párrafos marcados como
  `heading`. Cada elemento de lista empieza párrafo. Se quitan las marcas de Markdown
  (énfasis, enlaces, código, comentarios HTML); los números de las listas numeradas se conservan.
- `.txt`: párrafos separados por líneas en blanco; el título sale del nombre del archivo.

Si el servidor tiene `YGLASS_TOKEN`, hay que enviarlo como `?token=` o `Authorization: Bearer`.
"""

from __future__ import annotations

import hmac
import os
import re
import unicodedata
from dataclasses import dataclass
from pathlib import Path

from fastapi import APIRouter, Depends, HTTPException, Request

from .config import Settings
from .paths import default_scripts_dir

SUFFIXES = (".md", ".txt")
MAX_SCRIPT_BYTES = 256 * 1024
WORDS_PER_MINUTE = 140  # lectura en voz alta, para estimar la duración

_HEADING = re.compile(r"^(#{1,6})\s+(.*?)\s*#*\s*$")
_BULLET = re.compile(r"^\s*[-*+]\s+")
_NUMBERED = re.compile(r"^\s*\d+[.)]\s+")
_HTML_COMMENT = re.compile(r"<!--.*?-->", re.S)
_IMAGE = re.compile(r"!\[[^\]]*\]\([^)]*\)")
_LINK = re.compile(r"\[([^\]]+)\]\([^)]*\)")
_EMPHASIS = re.compile(r"(\*\*|__|\*|_|`|~~)(?=\S)(.+?)(?<=\S)\1")


@dataclass(frozen=True)
class Paragraph:
    text: str
    heading: bool = False

    def as_dict(self) -> dict:
        return {"text": self.text, "heading": self.heading}


@dataclass(frozen=True)
class Script:
    id: str
    title: str
    paragraphs: list[Paragraph]

    @property
    def words(self) -> int:
        return sum(len(p.text.split()) for p in self.paragraphs)

    def summary(self) -> dict:
        return {
            "id": self.id,
            "title": self.title,
            "paragraphs": len(self.paragraphs),
            "words": self.words,
            "minutes": round(self.words / WORDS_PER_MINUTE, 1),
        }

    def as_dict(self) -> dict:
        return {
            **self.summary(),
            "paragraphs": [p.as_dict() for p in self.paragraphs],
            "text": "\n\n".join(p.text for p in self.paragraphs),
        }


def slug(name: str) -> str:
    """'Cambio de filtro (v2)' → 'cambio-de-filtro-v2': ASCII, minúsculas y guiones."""
    ascii_name = unicodedata.normalize("NFKD", name).encode("ascii", "ignore").decode()
    return re.sub(r"[^a-z0-9]+", "-", ascii_name.lower()).strip("-") or "guion"


def _strip_inline(text: str) -> str:
    text = _IMAGE.sub("", text)
    text = _LINK.sub(r"\1", text)
    for _ in range(3):  # énfasis anidado: **_así_**
        text = _EMPHASIS.sub(r"\2", text)
    return re.sub(r"\s+", " ", text).strip()


def parse_markdown(source: str) -> tuple[str | None, list[Paragraph]]:
    """Devuelve (título del primer `# `, párrafos sin marcas de Markdown)."""
    source = _HTML_COMMENT.sub("", source)
    title: str | None = None
    paragraphs: list[Paragraph] = []
    current: list[str] = []
    in_code = False

    def flush() -> None:
        text = _strip_inline(" ".join(current))
        if text:
            paragraphs.append(Paragraph(text))
        current.clear()

    for raw in source.splitlines():
        line = raw.rstrip()
        if line.lstrip().startswith("```"):
            in_code = not in_code
            flush()
            continue
        if in_code or re.fullmatch(r"\s*([-*_])(\s*\1){2,}\s*", line):  # código o separador ---
            continue
        if not line.strip():
            flush()
            continue
        if m := _HEADING.match(line):
            flush()
            text = _strip_inline(m.group(2))
            if len(m.group(1)) == 1 and title is None and not paragraphs:
                title = text
            elif text:
                paragraphs.append(Paragraph(text, heading=True))
            continue
        if _BULLET.match(line) or _NUMBERED.match(line):
            flush()
            line = _BULLET.sub("", line)
        if line.lstrip().startswith(">"):
            line = line.lstrip()[1:]
        current.append(line.strip())
    flush()
    return title, paragraphs


def parse_text(source: str) -> list[Paragraph]:
    blocks = re.split(r"\n\s*\n", source)
    return [Paragraph(t) for b in blocks if (t := re.sub(r"\s+", " ", b).strip())]


def load_script(path: Path, script_id: str | None = None) -> Script:
    source = path.read_text(encoding="utf-8", errors="replace")
    if path.suffix.lower() == ".md":
        title, paragraphs = parse_markdown(source)
    else:
        title, paragraphs = None, parse_text(source)
    title = title or path.stem.replace("-", " ").replace("_", " ").strip().capitalize()
    return Script(script_id or slug(path.stem), title, paragraphs)


def scripts_dir() -> Path:
    custom = (os.environ.get("YGLASS_SCRIPTS_DIR") or "").strip()
    return Path(custom).expanduser() if custom else default_scripts_dir()


def find_scripts(folder: Path) -> dict[str, Path]:
    """id → archivo. Solo archivos `.md`/`.txt` de la carpeta (sin subcarpetas ni enlaces fuera)."""
    found: dict[str, Path] = {}
    if not folder.is_dir():
        return found
    root = folder.resolve()
    for path in sorted(folder.iterdir()):
        if path.suffix.lower() not in SUFFIXES or path.name.startswith(".") or not path.is_file():
            continue
        if path.resolve().parent != root or path.stat().st_size > MAX_SCRIPT_BYTES:
            continue
        found.setdefault(slug(path.stem), path)
    return found


def router(settings: Settings, folder: Path | None = None) -> APIRouter:
    """Router de guiones. [folder] fija la carpeta (tests); si no, se lee `YGLASS_SCRIPTS_DIR`."""

    def check_token(request: Request) -> None:
        if not settings.auth_token:
            return
        auth = request.headers.get("authorization", "")
        given = request.query_params.get("token") or (auth[7:] if auth.lower().startswith("bearer ") else "")
        if not hmac.compare_digest(given.encode(), settings.auth_token.encode()):
            raise HTTPException(status_code=401, detail="Token no válido.")

    api = APIRouter(prefix="/api/scripts", tags=["teleprompter"], dependencies=[Depends(check_token)])

    @api.get("")
    async def list_scripts() -> dict:
        paths = find_scripts(folder or scripts_dir())
        return {"scripts": [load_script(p, sid).summary() for sid, p in paths.items()]}

    @api.get("/{script_id}")
    async def get_script(script_id: str) -> dict:
        path = find_scripts(folder or scripts_dir()).get(script_id)
        if path is None:
            raise HTTPException(status_code=404, detail=f"No existe el guion {script_id!r}.")
        return load_script(path, script_id).as_dict()

    return api
