from yglass_server.hud import clean, format_for_hud


def test_clean_strips_markdown_and_bullets():
    text = "## Título\n- **Tornillo** M4\n2) `Arandela`\n\nfin"
    assert clean(text) == "Título Tornillo M4 Arandela fin"


def test_short_text_is_unchanged():
    assert format_for_hud("Es un tornillo M4.", max_lines=3, width=34) == ["Es un tornillo M4."]


def test_wraps_to_width():
    lines = format_for_hud("uno dos tres cuatro cinco seis siete ocho", max_lines=5, width=10)
    assert all(len(line) <= 10 for line in lines)
    assert " ".join(lines) == "uno dos tres cuatro cinco seis siete ocho"


def test_truncates_with_ellipsis():
    text = " ".join(["palabra"] * 40)
    lines = format_for_hud(text, max_lines=3, width=20)
    assert len(lines) == 3
    assert lines[-1].endswith("…")
    assert all(len(line) <= 20 for line in lines)


def test_empty():
    assert format_for_hud("   ") == []
