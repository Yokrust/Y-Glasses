"""Rutas por defecto de data/ y scripts/: YGLASS_HOME o el directorio de trabajo (paths.py)."""

from pathlib import Path

from yglass_server.inventory import SQLiteStore, open_store
from yglass_server.paths import BUNDLED_SCRIPTS_DIR, default_inventory_db, default_scripts_dir, home_dir
from yglass_server.teleprompter import scripts_dir

SERVER_DIR = Path(__file__).resolve().parents[1]


def test_home_is_the_working_directory_by_default(tmp_path, monkeypatch):
    monkeypatch.delenv("YGLASS_HOME", raising=False)
    monkeypatch.chdir(tmp_path)
    assert home_dir() == tmp_path
    assert default_inventory_db() == tmp_path / "data" / "inventory.db"
    assert default_scripts_dir() == tmp_path / "scripts"


def test_yglass_home_wins_over_the_working_directory(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    assert home_dir({"YGLASS_HOME": "/srv/yglasses"}) == Path("/srv/yglasses").resolve()
    # Relativa: respecto al directorio de trabajo.
    assert home_dir({"YGLASS_HOME": "casa"}) == tmp_path.resolve() / "casa"
    assert home_dir({"YGLASS_HOME": "  "}) == tmp_path


def test_running_from_server_dir_keeps_the_old_paths(monkeypatch):
    """`uv run yglass-server` desde server/ (y el LaunchAgent y systemd): como antes."""
    monkeypatch.delenv("YGLASS_HOME", raising=False)
    monkeypatch.delenv("YGLASS_SCRIPTS_DIR", raising=False)
    monkeypatch.chdir(SERVER_DIR)
    assert scripts_dir() == SERVER_DIR / "scripts" == BUNDLED_SCRIPTS_DIR
    assert default_inventory_db() == SERVER_DIR / "data" / "inventory.db"


def test_inventory_db_follows_home(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    store = open_store({"YGLASS_HOME": str(tmp_path / "h")})
    try:
        assert isinstance(store, SQLiteStore)
        assert Path(store.path) == tmp_path.resolve() / "h" / "data" / "inventory.db"
        assert Path(store.path).is_file()
    finally:
        store.close()
    # YGLASS_INVENTORY_DB sigue mandando.
    store = open_store({"YGLASS_HOME": str(tmp_path / "h"), "YGLASS_INVENTORY_DB": str(tmp_path / "x.db")})
    try:
        assert store.path == str(tmp_path / "x.db")
    finally:
        store.close()


def test_scripts_dir_follows_home_unless_set(tmp_path, monkeypatch):
    monkeypatch.delenv("YGLASS_SCRIPTS_DIR", raising=False)
    monkeypatch.setenv("YGLASS_HOME", str(tmp_path))
    assert scripts_dir() == tmp_path.resolve() / "scripts"
    monkeypatch.setenv("YGLASS_SCRIPTS_DIR", str(tmp_path / "otros"))
    assert scripts_dir() == tmp_path / "otros"
