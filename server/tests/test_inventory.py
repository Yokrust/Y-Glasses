import sys
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from yglass_server.app import create_app
from yglass_server.config import Settings
from yglass_server.inventory import (
    InsufficientStock,
    Item,
    NotFound,
    SQLiteStore,
    create_router,
    open_store,
)
from yglass_server.stt import MockSTT
from yglass_server.vlm import MockVLM

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "tools"))
import inventory_seed  # noqa: E402

BOLT = Item(codigo="2010000000014", nombre="Tornillo M8×30", referencia="DIN933-M8X30", ubicacion="A-01-1",
            stock=10, stock_minimo=5)
LOW = Item(codigo="2020000000020", nombre="Rodamiento 6205-2RS", referencia="6205-2RS", ubicacion="B-02-2",
           stock=2, stock_minimo=10)
TEXT = Item(codigo="YG-KIT/0001", nombre="Kit bomba P-101", ubicacion="E-01-1", stock=1)
UPC = Item(codigo="0123456789012", nombre="Producto UPC", stock=3)


@pytest.fixture
def store() -> SQLiteStore:
    s = SQLiteStore(":memory:")
    for item in (BOLT, LOW, TEXT, UPC):
        s.upsert(item)
    return s


def client_for(store, token: str | None = None) -> TestClient:
    app = FastAPI()
    app.include_router(create_router(Settings(auth_token=token), store=store))
    return TestClient(app)


# ── Store ─────────────────────────────────────────────────────────────────────


def test_store_get_and_bajo_minimo(store):
    got = store.get(BOLT.codigo)
    assert got.nombre == BOLT.nombre and got.stock == 10 and not got.bajo_minimo
    assert got.actualizado.endswith("Z")
    assert store.get(LOW.codigo).bajo_minimo
    assert store.get("0000000000000") is None


def test_store_upc_and_ean_are_the_same_code(store):
    assert store.get("123456789012").codigo == UPC.codigo  # UPC-A leído como 12 dígitos
    store.upsert(Item(codigo="987654321098", nombre="Guardado como UPC-A"))
    assert store.get("0987654321098").nombre == "Guardado como UPC-A"


def test_store_adjust_is_validated(store):
    assert store.adjust(BOLT.codigo, -3).stock == 7
    assert store.adjust(BOLT.codigo, +1).stock == 8
    with pytest.raises(InsufficientStock) as exc:
        store.adjust(LOW.codigo, -3)
    assert exc.value.stock == 2
    assert store.get(LOW.codigo).stock == 2  # no se ha tocado
    with pytest.raises(NotFound):
        store.adjust("nada", -1)


def test_store_adjust_concurrent_never_goes_negative(tmp_path):
    s = SQLiteStore(tmp_path / "inv.db")
    s.upsert(Item(codigo="X", nombre="x", stock=20))

    def take(_):
        try:
            s.adjust("X", -1)
            return 1
        except InsufficientStock:
            return 0

    with ThreadPoolExecutor(8) as pool:
        taken = sum(pool.map(take, range(50)))
    assert taken == 20 and s.get("X").stock == 0


def test_store_search(store):
    assert [i.codigo for i in store.search("rodamiento")] == [LOW.codigo]
    assert [i.codigo for i in store.search("a-01")] == [BOLT.codigo]  # ubicación, sin mayúsculas
    assert [i.codigo for i in store.search("DIN933")] == [BOLT.codigo]  # referencia
    assert store.search("%") == []  # comodines escapados
    assert len(store.search("")) == 4
    assert len(store.search("", limit=2)) == 2


def test_open_store_uses_env(tmp_path):
    s = open_store({"YGLASS_INVENTORY_DB": str(tmp_path / "sub" / "inv.db")})
    assert isinstance(s, SQLiteStore) and (tmp_path / "sub" / "inv.db").exists()


# ── API ───────────────────────────────────────────────────────────────────────


def test_api_get(store):
    c = client_for(store)
    r = c.get(f"/api/inventory/{LOW.codigo}")
    assert r.status_code == 200
    body = r.json()
    assert body["nombre"] == LOW.nombre and body["ubicacion"] == "B-02-2"
    assert body["stock"] == 2 and body["stock_minimo"] == 10 and body["bajo_minimo"] is True
    assert set(body) == {"codigo", "nombre", "referencia", "ubicacion", "stock", "stock_minimo", "notas",
                         "actualizado", "bajo_minimo"}


def test_api_get_not_found(store):
    r = client_for(store).get("/api/inventory/2000000000000")
    assert r.status_code == 404 and r.json()["detail"] == "No está en el inventario"


def test_api_text_code_with_slash(store):
    c = client_for(store)
    assert c.get("/api/inventory/YG-KIT%2F0001").json()["nombre"] == TEXT.nombre
    r = c.post("/api/inventory/YG-KIT%2F0001/adjust", json={"delta": -1})
    assert r.status_code == 200 and r.json()["stock"] == 0


def test_api_adjust(store):
    c = client_for(store)
    r = c.post(f"/api/inventory/{BOLT.codigo}/adjust", json={"delta": -1})
    assert r.status_code == 200 and r.json()["stock"] == 9
    r = c.post(f"/api/inventory/{BOLT.codigo}/adjust", json={"delta": 5})
    assert r.json()["stock"] == 14
    assert c.get(f"/api/inventory/{BOLT.codigo}").json()["stock"] == 14


def test_api_adjust_negative_stock_is_rejected(store):
    r = client_for(store).post(f"/api/inventory/{LOW.codigo}/adjust", json={"delta": -3})
    assert r.status_code == 409
    assert r.json() == {"detail": "Stock insuficiente: hay 2 y se piden 3", "stock": 2}


@pytest.mark.parametrize("body", [{"delta": 0}, {"delta": 10**6}, {"delta": "uno"}, {}, {"delta": 1.5}])
def test_api_adjust_bad_delta(store, body):
    r = client_for(store).post(f"/api/inventory/{BOLT.codigo}/adjust", json=body)
    assert r.status_code == 422
    assert store.get(BOLT.codigo).stock == 10


def test_api_adjust_not_found(store):
    r = client_for(store).post("/api/inventory/nada/adjust", json={"delta": 1})
    assert r.status_code == 404


def test_api_search(store):
    c = client_for(store)
    assert [i["codigo"] for i in c.get("/api/inventory", params={"q": "tornillo"}).json()["items"]] == [BOLT.codigo]
    assert len(c.get("/api/inventory").json()["items"]) == 4
    assert len(c.get("/api/inventory", params={"limit": 1}).json()["items"]) == 1


def test_api_token(store):
    c = client_for(store, token="s3cret")
    url = f"/api/inventory/{BOLT.codigo}"
    assert c.get(url).status_code == 401
    assert c.get(url, params={"token": "mal"}).status_code == 401
    assert c.get(url, headers={"Authorization": "Bearer mal"}).status_code == 401
    assert c.get(url, params={"token": "s3cret"}).status_code == 200
    assert c.get(url, headers={"Authorization": "Bearer s3cret"}).status_code == 200
    assert c.post(f"{url}/adjust", json={"delta": -1}).status_code == 401
    assert c.get("/api/inventory").status_code == 401
    assert store.get(BOLT.codigo).stock == 10


def test_api_store_unavailable():
    def broken():
        raise RuntimeError("sin psycopg")

    app = FastAPI()
    app.include_router(create_router(Settings(), factory=broken))
    r = TestClient(app).get("/api/inventory/123")
    assert r.status_code == 503 and "sin psycopg" in r.json()["detail"]


def test_create_app_includes_inventory(monkeypatch):
    monkeypatch.setenv("YGLASS_INVENTORY_DB", ":memory:")
    app = create_app(Settings(auth_token="t"), stt=MockSTT(""), vlm=MockVLM())
    with TestClient(app) as c:
        assert c.get("/api/inventory/123", params={"token": "t"}).status_code == 404
        assert c.get("/api/inventory/123").status_code == 401


# ── Datos de ejemplo ──────────────────────────────────────────────────────────


def test_sample_csv_is_valid_and_internal():
    items = inventory_seed.read_items(inventory_seed.SAMPLE)
    assert 18 <= len(items) <= 25
    eans = [i.codigo for i in items if i.codigo.isdigit()]
    assert len(eans) >= 15
    for code in eans:
        assert len(code) == 13 and inventory_seed.gtin_ok(code), code
        assert 20 <= int(code[:2]) <= 29, f"{code} no es de uso interno"
    assert any(i.bajo_minimo for i in items) and any(i.stock == 0 for i in items)
    assert any(not i.codigo.isdigit() for i in items)  # alguno para QR / Data Matrix
    assert any(i.nombre == 'Filtro de aceite rosca 3/4"-16 UNF' for i in items)  # comillas escapadas


def test_seed_loads_and_replaces(tmp_path, capsys):
    db = tmp_path / "inv.db"
    assert inventory_seed.main(["--db", str(db)]) == 0
    s = SQLiteStore(db)
    n = s.count()
    assert n >= 18
    csv = tmp_path / "mio.csv"
    csv.write_text("codigo;nombre;stock\n2990000000015;Mío;4\n", encoding="utf-8")
    inventory_seed.main([str(csv), "--db", str(db)])
    assert s.count() == n + 1
    inventory_seed.main([str(csv), "--db", str(db), "--replace"])
    assert s.count() == 1 and s.get("2990000000015").stock == 4
