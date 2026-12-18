"""Configuración del log y formato `clave=valor` de las líneas que se miden en las pruebas.

Las líneas de eventos del servidor (ver README → "Logs para medir") acaban en campos
`clave=valor` separados por espacios: fáciles de leer con `grep -oE 'clave=[0-9]+'` o con awk.
Los campos que no aplican (p. ej. `audio_ms` en una pregunta por texto) no se escriben.
"""

from __future__ import annotations

import logging
import math
import statistics
from collections.abc import Iterable, Mapping
from typing import Any

FORMAT = "%(asctime)s %(levelname)s %(name)s: %(message)s"
LEVELS = ("DEBUG", "INFO", "WARNING", "ERROR", "CRITICAL")
# Loggers propios: YGLASS_LOG_LEVEL=DEBUG solo los afecta a ellos. Las bibliotecas (httpx,
# httpcore, uvicorn…) se quedan en INFO: en DEBUG son muy ruidosas y alguna vuelca cabeceras.
OWN_LOGGERS = ("yglass", "yglass_server")


def kv(**fields: Any) -> str:
    """`a=1 b=true c='texto'`. Omite los None; los bool van en minúsculas y el texto con repr()."""
    parts = []
    for key, value in fields.items():
        if value is None:
            continue
        if isinstance(value, bool):
            value = "true" if value else "false"
        elif isinstance(value, str):
            value = repr(value)
        parts.append(f"{key}={value}")
    return " ".join(parts)


def stats_ms(values: Iterable[int]) -> dict[str, int]:
    """Mediana, p90 (rango más cercano, como `estadisticas` de glass-bench-common.sh) y máximo."""
    data = sorted(values)
    if not data:
        return {}
    k = max(1, math.ceil(0.9 * len(data)))
    return {"p50": round(statistics.median(data)), "p90": data[k - 1], "max": data[-1]}


def parse_level(env: Mapping[str, str]) -> tuple[int, str | None]:
    """Nivel de YGLASS_LOG_LEVEL (por defecto INFO). Devuelve (nivel, aviso si no era válido)."""
    raw = (env.get("YGLASS_LOG_LEVEL") or "").strip().upper()
    if not raw:
        return logging.INFO, None
    if raw == "WARN":
        raw = "WARNING"
    if raw not in LEVELS:
        return logging.INFO, f"YGLASS_LOG_LEVEL={raw!r} no es válido (usa {' | '.join(LEVELS)}): se usa INFO."
    return getattr(logging, raw), None


def configure_logging(env: Mapping[str, str]) -> int:
    """Configura el log de `yglass-server` a stderr. Devuelve el nivel elegido."""
    level, warning = parse_level(env)
    # La raíz (bibliotecas) nunca baja de INFO; los loggers propios siguen YGLASS_LOG_LEVEL.
    logging.basicConfig(level=max(level, logging.INFO), format=FORMAT)
    for name in OWN_LOGGERS:
        logging.getLogger(name).setLevel(level)
    if warning:
        logging.getLogger("yglass").warning(warning)
    return level
