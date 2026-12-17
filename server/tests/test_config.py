from yglass_server.config import Settings
from yglass_server.stt import DEFAULT_WHISPER_PROMPT


def test_whisper_settings_from_env(monkeypatch):
    s = Settings.from_env()
    assert s.whisper_prompt == DEFAULT_WHISPER_PROMPT
    assert (s.whisper_device, s.whisper_compute_type) == ("auto", None)
    assert s.memory_turns == 3

    monkeypatch.setenv("YGLASS_WHISPER_PROMPT", "none")
    monkeypatch.setenv("YGLASS_WHISPER_DEVICE", "mps")
    monkeypatch.setenv("YGLASS_MEMORY_TURNS", "0")
    s = Settings.from_env()
    assert s.whisper_prompt is None and s.whisper_device == "mps" and s.memory_turns == 0
