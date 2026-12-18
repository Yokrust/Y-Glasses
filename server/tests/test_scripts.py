"""Guiones del teleprompter: /api/scripts, lectura de .md/.txt y token."""

from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from yglass_server.app import create_app
from yglass_server.config import Settings
from yglass_server.paths import BUNDLED_SCRIPTS_DIR
from yglass_server.stt import MockSTT
from yglass_server.teleprompter import find_scripts, load_script, parse_markdown, slug
from yglass_server.vlm import MockVLM


@pytest.fixture
def scripts(tmp_path, monkeypatch) -> Path:
    (tmp_path / "Paso a paso.md").write_text(
        "# Mi procedimiento\n\n"
        "Intro con **negrita** y un [enlace](http://x).\n"
        "que sigue en otra línea.\n\n"
        "## Primera parte\n\n"
        "1. Afloja la tapa.\n"
        "2. Saca el *cartucho*.\n"
        "- viñeta suelta\n\n"
        "```\ncódigo que no se lee\n```\n"
        "---\n"
        "Fin.\n",
        encoding="utf-8",
    )
    (tmp_path / "charla.txt").write_text("Hola a todos.\n\nSegundo   párrafo\ncon salto.\n", encoding="utf-8")
    (tmp_path / "notas.pdf").write_bytes(b"%PDF")  # se ignora
    (tmp_path / ".oculto.md").write_text("# no\n")
    monkeypatch.setenv("YGLASS_SCRIPTS_DIR", str(tmp_path))
    return tmp_path


def make_client(**settings) -> TestClient:
    return TestClient(create_app(Settings(**settings), stt=MockSTT(), vlm=MockVLM()))


def test_list_scripts(scripts):
    with make_client() as client:
        body = client.get("/api/scripts").json()
    assert sorted(s["id"] for s in body["scripts"]) == ["charla", "paso-a-paso"]
    by_id = {s["id"]: s for s in body["scripts"]}
    assert by_id["paso-a-paso"]["title"] == "Mi procedimiento"
    assert by_id["charla"]["title"] == "Charla"
    assert by_id["charla"]["words"] == 7 and by_id["charla"]["paragraphs"] == 2
    assert by_id["charla"]["minutes"] >= 0


def test_get_markdown_script(scripts):
    with make_client() as client:
        body = client.get("/api/scripts/paso-a-paso").json()
    assert body["title"] == "Mi procedimiento"
    assert body["paragraphs"] == [
        {"text": "Intro con negrita y un enlace. que sigue en otra línea.", "heading": False},
        {"text": "Primera parte", "heading": True},
        {"text": "1. Afloja la tapa.", "heading": False},
        {"text": "2. Saca el cartucho.", "heading": False},
        {"text": "viñeta suelta", "heading": False},
        {"text": "Fin.", "heading": False},
    ]
    assert body["text"].startswith("Intro con negrita")
    assert "\n\n1. Afloja la tapa." in body["text"]


def test_get_text_script(scripts):
    with make_client() as client:
        body = client.get("/api/scripts/charla").json()
    assert [p["text"] for p in body["paragraphs"]] == ["Hola a todos.", "Segundo párrafo con salto."]


def test_unknown_script_and_path_traversal(scripts):
    (scripts.parent / "fuera.md").write_text("# secreto\n")
    with make_client() as client:
        assert client.get("/api/scripts/nada").status_code == 404
        assert client.get("/api/scripts/..%2Ffuera").status_code == 404
        assert client.get("/api/scripts/oculto").status_code == 404


def test_token_is_required_when_configured(scripts):
    with make_client(auth_token="secreto") as client:
        assert client.get("/api/scripts").status_code == 401
        assert client.get("/api/scripts?token=malo").status_code == 401
        assert client.get("/api/scripts/charla").status_code == 401
        assert client.get("/api/scripts?token=secreto").status_code == 200
        ok = client.get("/api/scripts/charla", headers={"Authorization": "Bearer secreto"})
        assert ok.status_code == 200 and ok.json()["id"] == "charla"


def test_missing_folder_is_an_empty_list(tmp_path, monkeypatch):
    monkeypatch.setenv("YGLASS_SCRIPTS_DIR", str(tmp_path / "no-existe"))
    with make_client() as client:
        assert client.get("/api/scripts").json() == {"scripts": []}


def test_bundled_examples_parse():
    found = find_scripts(BUNDLED_SCRIPTS_DIR)
    assert {"cambio-filtro-hidraulico", "presentacion-y-glasses"} <= found.keys()
    proc = load_script(found["cambio-filtro-hidraulico"])
    assert proc.title == "Cambio del filtro hidráulico"
    assert sum(p.heading for p in proc.paragraphs) == 4
    assert any(p.text.startswith("11. Enrosca la tapa") for p in proc.paragraphs)
    assert not any("<!--" in p.text for p in proc.paragraphs)
    talk = load_script(found["presentacion-y-glasses"])
    assert 120 < talk.words < 300


def test_slug_and_nested_emphasis():
    assert slug("Cambio de Filtro (v2)") == "cambio-de-filtro-v2"
    assert slug("Ñandú ágil") == "nandu-agil"
    assert parse_markdown("**_Muy_ importante**")[1][0].text == "Muy importante"
