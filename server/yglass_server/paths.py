"""Carpeta de datos del servidor: de ella cuelgan `data/` (inventario SQLite) y `scripts/` (guiones).

Es `YGLASS_HOME` si está definida y, si no, el directorio de trabajo. Así las rutas por defecto
no dependen de dónde esté instalado el paquete (editable en `server/`, en el `site-packages` de
un venv o dentro de la imagen Docker). Desde `server/` (`uv run yglass-server`, el LaunchAgent
de macOS y la unidad de systemd) dan lo mismo que antes: `server/data` y `server/scripts`.
"""

from __future__ import annotations

import os
from collections.abc import Mapping
from pathlib import Path

# Guiones de ejemplo que vienen con el repositorio (server/scripts), para tests y herramientas.
BUNDLED_SCRIPTS_DIR = Path(__file__).resolve().parents[1] / "scripts"


def home_dir(env: Mapping[str, str] | None = None) -> Path:
    env = os.environ if env is None else env
    home = (env.get("YGLASS_HOME") or "").strip()
    return Path(home).expanduser().resolve() if home else Path.cwd()


def default_inventory_db(env: Mapping[str, str] | None = None) -> Path:
    return home_dir(env) / "data" / "inventory.db"


def default_scripts_dir(env: Mapping[str, str] | None = None) -> Path:
    return home_dir(env) / "scripts"
