"""Inventario de productos: API REST `/api/inventory` para el modo escaneo de las gafas.

Las gafas escanean un código (EAN/UPC, QR, Data Matrix…), piden su ficha y pueden ajustar el
stock de uno en uno. Endpoints (mismo token que el WebSocket: `?token=` o `Authorization: Bearer`):

- `GET  /api/inventory?q=texto&limit=20` → `{"items": [ficha, …]}` (busca en código, nombre,
  referencia y ubicación; sin `q`, los primeros por código).
- `GET  /api/inventory/{código}` → ficha, o 404.
- `POST /api/inventory/{código}/adjust` con `{"delta": -1}` → ficha actualizada; 404 si no
  existe, 409 si el stock quedaría negativo (con el stock actual en `stock`).

Ficha: `codigo`, `nombre`, `referencia`, `ubicacion`, `stock`, `stock_minimo`, `notas`,
`actualizado` (ISO 8601, UTC) y `bajo_minimo` (calculado: `stock < stock_minimo`).

Base de datos, detrás de una interfaz mínima ([InventoryStore]) y SQL estándar:

- **SQLite** por defecto (biblioteca estándar), en `YGLASS_INVENTORY_DB`
  (por defecto `data/inventory.db` en `YGLASS_HOME` o el directorio de trabajo, es decir,
  `server/data/inventory.db` desde `server/`; `:memory:` para pruebas).
- **PostgreSQL** si se define `YGLASS_DATABASE_URL` (`postgresql://usuario:clave@host/bd`);
  necesita `psycopg` (`uv sync --extra postgres`).

La tabla `inventory` se crea si no existe. Datos de ejemplo: `tools/inventory_seed.py`.
"""

from __future__ import annotations

import hmac
import os
import sqlite3
import threading
from collections.abc import Callable, Iterable, Iterator, Mapping
from contextlib import contextmanager
from dataclasses import asdict, dataclass, replace
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Protocol

from fastapi import APIRouter, Depends, HTTPException, Request
from fastapi.responses import JSONResponse
from pydantic import BaseModel, Field

from .config import Settings
from .paths import default_inventory_db

MAX_CODE_LEN = 128
MAX_DELTA = 100_000

COLUMNS = ("codigo", "nombre", "referencia", "ubicacion", "stock", "stock_minimo", "notas", "actualizado")
_COLS = ", ".join(COLUMNS)

SCHEMA = """
CREATE TABLE IF NOT EXISTS inventory (
    codigo       TEXT PRIMARY KEY,
    nombre       TEXT NOT NULL,
    referencia   TEXT NOT NULL DEFAULT '',
    ubicacion    TEXT NOT NULL DEFAULT '',
    stock        INTEGER NOT NULL DEFAULT 0 CHECK (stock >= 0),
    stock_minimo INTEGER NOT NULL DEFAULT 0 CHECK (stock_minimo >= 0),
    notas        TEXT NOT NULL DEFAULT '',
    actualizado  TEXT NOT NULL
)
"""


def now_iso() -> str:
    return datetime.now(timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")


@dataclass(frozen=True)
class Item:
    """Una ficha del inventario."""

    codigo: str
    nombre: str
    referencia: str = ""
    ubicacion: str = ""
    stock: int = 0
    stock_minimo: int = 0
    notas: str = ""
    actualizado: str = ""

    @property
    def bajo_minimo(self) -> bool:
        return self.stock < self.stock_minimo

    def to_json(self) -> dict[str, Any]:
        return {**asdict(self), "bajo_minimo": self.bajo_minimo}

    @classmethod
    def from_row(cls, row: Iterable[Any]) -> "Item":
        d = dict(zip(COLUMNS, row))
        upd = d["actualizado"]
        # Una vista de PostgreSQL puede dar un timestamptz: se normaliza a texto ISO.
        if isinstance(upd, datetime):
            upd = upd.astimezone(timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")
        return cls(
            codigo=str(d["codigo"]),
            nombre=d["nombre"] or "",
            referencia=d["referencia"] or "",
            ubicacion=d["ubicacion"] or "",
            stock=int(d["stock"] or 0),
            stock_minimo=int(d["stock_minimo"] or 0),
            notas=d["notas"] or "",
            actualizado=str(upd or ""),
        )


class NotFound(LookupError):
    pass


class InsufficientStock(ValueError):
    def __init__(self, stock: int, delta: int):
        super().__init__(f"Stock insuficiente: hay {stock} y se piden {-delta}")
        self.stock = stock
        self.delta = delta


class InventoryStore(Protocol):
    """Lo mínimo que necesita la API. Cualquier base de datos que lo cumpla sirve."""

    def get(self, code: str) -> Item | None: ...

    def search(self, q: str, limit: int = 20) -> list[Item]: ...

    def adjust(self, code: str, delta: int) -> Item:
        """Suma [delta] al stock de forma atómica. NotFound / InsufficientStock si no se puede."""
        ...

    def upsert(self, item: Item) -> None: ...

    def clear(self) -> None: ...

    def count(self) -> int: ...


def code_candidates(code: str) -> list[str]:
    """El código tal cual y su equivalente UPC-A ↔ EAN-13 (un UPC-A es un EAN-13 que empieza por 0)."""
    out = [code]
    if code.isdigit():
        if len(code) == 12:
            out.append("0" + code)
        elif len(code) == 13 and code.startswith("0"):
            out.append(code[1:])
    return out


def _like_pattern(q: str) -> str:
    escaped = q.lower().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
    return f"%{escaped}%"


class SqlStore:
    """SQL estándar sobre DB-API. Las subclases dan la conexión y el estilo de parámetros."""

    placeholder = "?"

    @contextmanager
    def _cursor(self) -> Iterator[Any]:  # pragma: no cover - lo implementan las subclases
        raise NotImplementedError
        yield

    def _sql(self, sql: str) -> str:
        return sql if self.placeholder == "?" else sql.replace("?", self.placeholder)

    def _exec(self, cur: Any, sql: str, params: tuple = ()) -> Any:
        cur.execute(self._sql(sql), params)
        return cur

    def init_schema(self) -> None:
        with self._cursor() as cur:
            self._exec(cur, SCHEMA)

    def get(self, code: str) -> Item | None:
        with self._cursor() as cur:
            for c in code_candidates(code):
                row = self._exec(cur, f"SELECT {_COLS} FROM inventory WHERE codigo = ?", (c,)).fetchone()
                if row:
                    return Item.from_row(row)
        return None

    def search(self, q: str, limit: int = 20) -> list[Item]:
        with self._cursor() as cur:
            if not q.strip():
                rows = self._exec(cur, f"SELECT {_COLS} FROM inventory ORDER BY codigo LIMIT ?", (limit,)).fetchall()
            else:
                p = _like_pattern(q.strip())
                fields = ("codigo", "nombre", "referencia", "ubicacion")
                where = " OR ".join(f"lower({f}) LIKE ? ESCAPE '\\'" for f in fields)
                rows = self._exec(
                    cur,
                    f"SELECT {_COLS} FROM inventory WHERE {where} ORDER BY nombre LIMIT ?",
                    (*([p] * len(fields)), limit),
                ).fetchall()
        return [Item.from_row(r) for r in rows]

    def adjust(self, code: str, delta: int) -> Item:
        with self._cursor() as cur:
            for c in code_candidates(code):
                row = self._exec(
                    cur,
                    f"UPDATE inventory SET stock = stock + ?, actualizado = ? "
                    f"WHERE codigo = ? AND stock + ? >= 0 RETURNING {_COLS}",
                    (delta, now_iso(), c, delta),
                ).fetchone()
                if row:
                    return Item.from_row(row)
                current = self._exec(cur, "SELECT stock FROM inventory WHERE codigo = ?", (c,)).fetchone()
                if current:
                    raise InsufficientStock(int(current[0]), delta)
        raise NotFound(code)

    def upsert(self, item: Item) -> None:
        it = item if item.actualizado else replace(item, actualizado=now_iso())
        values = tuple(getattr(it, c) for c in COLUMNS)
        updates = ", ".join(f"{c} = excluded.{c}" for c in COLUMNS[1:])
        with self._cursor() as cur:
            self._exec(
                cur,
                f"INSERT INTO inventory ({_COLS}) VALUES ({', '.join('?' * len(COLUMNS))}) "
                f"ON CONFLICT (codigo) DO UPDATE SET {updates}",
                values,
            )

    def clear(self) -> None:
        with self._cursor() as cur:
            self._exec(cur, "DELETE FROM inventory")

    def count(self) -> int:
        with self._cursor() as cur:
            return int(self._exec(cur, "SELECT count(*) FROM inventory").fetchone()[0])


class SQLiteStore(SqlStore):
    """SQLite con una sola conexión compartida (la API usa un hilo por petición: se serializa)."""

    def __init__(self, path: str | Path | None = None):
        self.path = str(default_inventory_db() if path is None else path)
        if self.path != ":memory:":
            Path(self.path).expanduser().parent.mkdir(parents=True, exist_ok=True)
        self._conn = sqlite3.connect(
            Path(self.path).expanduser() if self.path != ":memory:" else ":memory:",
            check_same_thread=False,
            isolation_level=None,  # autocommit: cada sentencia es su propia transacción
        )
        if self.path != ":memory:":
            self._conn.execute("PRAGMA journal_mode=WAL")
        self._lock = threading.Lock()
        self.init_schema()

    @contextmanager
    def _cursor(self) -> Iterator[sqlite3.Cursor]:
        with self._lock:
            cur = self._conn.cursor()
            try:
                yield cur
            finally:
                cur.close()

    def close(self) -> None:
        self._conn.close()


class PostgresStore(SqlStore):
    """PostgreSQL con psycopg 3: una conexión corta por operación (pocas peticiones, sin estado)."""

    placeholder = "%s"

    def __init__(self, url: str):
        try:
            import psycopg
        except ImportError as exc:  # pragma: no cover - depende del entorno
            raise RuntimeError("YGLASS_DATABASE_URL necesita psycopg: uv sync --extra postgres") from exc
        self._psycopg = psycopg
        self.url = url
        self.init_schema()

    @contextmanager
    def _cursor(self) -> Iterator[Any]:
        with self._psycopg.connect(self.url, autocommit=True, connect_timeout=5) as conn, conn.cursor() as cur:
            yield cur

    def close(self) -> None:
        pass


def open_store(env: Mapping[str, str] | None = None) -> InventoryStore:
    """Abre la base de datos según YGLASS_DATABASE_URL (PostgreSQL) o YGLASS_INVENTORY_DB (SQLite)."""
    env = os.environ if env is None else env
    url = (env.get("YGLASS_DATABASE_URL") or "").strip()
    if url:
        return PostgresStore(url)
    path = (env.get("YGLASS_INVENTORY_DB") or "").strip() or default_inventory_db(env)
    return SQLiteStore(path)


def describe_store(store: InventoryStore) -> str:
    if isinstance(store, SQLiteStore):
        return f"SQLite {store.path}"
    if isinstance(store, PostgresStore):
        return "PostgreSQL"
    return type(store).__name__


# ── API ───────────────────────────────────────────────────────────────────────


class AdjustBody(BaseModel):
    delta: int = Field(..., description="Unidades a sumar (negativo = retirar). No puede ser 0.")


def create_router(
    settings: Settings,
    store: InventoryStore | None = None,
    factory: Callable[[], InventoryStore] = open_store,
) -> APIRouter:
    """Router de `/api/inventory`. Usa [store] o, si no se da, abre la base de datos con [factory]
    en la primera petición (así arrancar el servidor no crea archivos ni conecta a PostgreSQL)."""
    router = APIRouter(prefix="/api/inventory", tags=["inventario"])
    lock = threading.Lock()
    holder: dict[str, InventoryStore] = {} if store is None else {"s": store}

    def get_store() -> InventoryStore:
        if "s" not in holder:
            with lock:
                if "s" not in holder:
                    try:
                        holder["s"] = factory()
                    except Exception as exc:
                        raise HTTPException(503, f"Inventario no disponible: {exc}") from exc
        return holder["s"]

    def check_token(request: Request) -> None:
        expected = settings.auth_token
        if not expected:
            return
        supplied = request.query_params.get("token") or ""
        auth = request.headers.get("authorization", "")
        if not supplied and auth.lower().startswith("bearer "):
            supplied = auth[7:].strip()
        if not hmac.compare_digest(supplied.encode(), expected.encode()):
            raise HTTPException(401, "Token no válido", headers={"WWW-Authenticate": "Bearer"})

    def clean_code(code: str) -> str:
        c = code.strip()
        if not c or len(c) > MAX_CODE_LEN:
            raise HTTPException(422, f"Código vacío o de más de {MAX_CODE_LEN} caracteres")
        return c

    deps = [Depends(check_token)]

    @router.get("", dependencies=deps)
    def search(q: str = "", limit: int = 20, s: InventoryStore = Depends(get_store)) -> dict:
        limit = max(1, min(limit, 200))
        return {"items": [i.to_json() for i in s.search(q, limit)]}

    # Primero la ruta más larga: {code:path} admite "/" (textos de Data Matrix) y "adjust" iría dentro.
    @router.post("/{code:path}/adjust", dependencies=deps)
    def adjust(code: str, body: AdjustBody, s: InventoryStore = Depends(get_store)):
        c = clean_code(code)
        if body.delta == 0 or abs(body.delta) > MAX_DELTA:
            raise HTTPException(422, f"delta debe ser distinto de 0 y como mucho ±{MAX_DELTA}")
        try:
            return s.adjust(c, body.delta).to_json()
        except NotFound:
            raise HTTPException(404, "No está en el inventario") from None
        except InsufficientStock as exc:
            return JSONResponse(status_code=409, content={"detail": str(exc), "stock": exc.stock})

    @router.get("/{code:path}", dependencies=deps)
    def get_item(code: str, s: InventoryStore = Depends(get_store)) -> dict:
        item = s.get(clean_code(code))
        if item is None:
            raise HTTPException(404, "No está en el inventario")
        return item.to_json()

    return router
