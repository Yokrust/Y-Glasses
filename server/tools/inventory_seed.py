"""Carga un CSV de productos en el inventario (SQLite por defecto, o PostgreSQL).

Uso (desde server/):

    uv run python tools/inventory_seed.py                       # datos de ejemplo → data/inventory.db
    uv run python tools/inventory_seed.py mis_productos.csv     # tu CSV
    uv run python tools/inventory_seed.py mis.csv --replace     # borra lo que hubiera antes
    uv run python tools/inventory_seed.py --db /tmp/inv.db      # otra base SQLite
    YGLASS_DATABASE_URL=postgresql://yglass:clave@localhost/planta \\
        uv run --extra postgres python tools/inventory_seed.py  # PostgreSQL

El destino se elige como en el servidor: `--database-url` / `YGLASS_DATABASE_URL` (PostgreSQL) o
`--db` / `YGLASS_INVENTORY_DB` (SQLite, por defecto `server/data/inventory.db`). Lee también el
`.env` del directorio actual.

CSV (UTF-8, con cabecera; separador `,` o `;`). Columnas: `codigo` y `nombre` obligatorias;
`referencia`, `ubicacion`, `stock`, `stock_minimo` y `notas` opcionales. Las filas con un código
que ya existe se actualizan (upsert). Avisa de los EAN/UPC con el dígito de control mal.

Los datos de ejemplo (`tools/inventory_sample.csv`) usan EAN-13 con prefijo 20–29, el rango
reservado para uso interno (circulación restringida): no son códigos de productos reales.
"""

from __future__ import annotations

import argparse
import csv
import io
import os
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from yglass_server.app import load_dotenv  # noqa: E402
from yglass_server.inventory import Item, describe_store, open_store  # noqa: E402

SAMPLE = Path(__file__).with_name("inventory_sample.csv")


def gtin_ok(code: str) -> bool:
    """Dígito de control de EAN-8, UPC-A (12), EAN-13 o GTIN-14."""
    digits = [int(c) for c in code]
    body, check = digits[:-1], digits[-1]
    total = sum(d * (3 if i % 2 == 0 else 1) for i, d in enumerate(reversed(body)))
    return (10 - total % 10) % 10 == check


def read_items(path: Path) -> list[Item]:
    text = path.read_text(encoding="utf-8-sig")
    header = text.splitlines()[0] if text else ""
    delimiter = ";" if header.count(";") > header.count(",") else ","  # Excel en español exporta con ;
    items = []
    for n, row in enumerate(csv.DictReader(io.StringIO(text, newline=""), delimiter=delimiter), start=2):
        row = {(k or "").strip().lower(): (v or "").strip() for k, v in row.items()}
        code, name = row.get("codigo", ""), row.get("nombre", "")
        if not code or not name:
            print(f"  línea {n}: sin codigo o nombre, se salta", file=sys.stderr)
            continue
        if code.isdigit() and len(code) in (8, 12, 13, 14) and not gtin_ok(code):
            print(f"  línea {n}: {code} tiene el dígito de control mal (se carga igual)", file=sys.stderr)
        items.append(
            Item(
                codigo=code,
                nombre=name,
                referencia=row.get("referencia", ""),
                ubicacion=row.get("ubicacion", ""),
                stock=int(row.get("stock") or 0),
                stock_minimo=int(row.get("stock_minimo") or 0),
                notas=row.get("notas", ""),
            )
        )
    return items


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="Carga productos en el inventario de Y-Glasses.")
    ap.add_argument("csv", nargs="?", type=Path, default=SAMPLE, help=f"CSV de productos (por defecto {SAMPLE.name})")
    ap.add_argument("--db", help="archivo SQLite (por defecto YGLASS_INVENTORY_DB o data/inventory.db)")
    ap.add_argument("--database-url", help="PostgreSQL (por defecto YGLASS_DATABASE_URL)")
    ap.add_argument("--replace", action="store_true", help="borra todo el inventario antes de cargar")
    args = ap.parse_args(argv)

    load_dotenv(Path.cwd() / ".env")
    env = dict(os.environ)
    if args.db:
        env["YGLASS_INVENTORY_DB"] = args.db
        env.pop("YGLASS_DATABASE_URL", None)
    if args.database_url:
        env["YGLASS_DATABASE_URL"] = args.database_url

    items = read_items(args.csv)
    store = open_store(env)
    if args.replace:
        store.clear()
    for item in items:
        store.upsert(item)
    print(f"{len(items)} productos cargados de {args.csv.name} en {describe_store(store)} ({store.count()} en total)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
