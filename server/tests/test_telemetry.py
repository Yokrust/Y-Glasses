"""HUD de telemetría: normalización, reglas, límite por tópico, snapshot, acks y puente MQTT.

Nada de esto necesita un broker real ni aiomqtt: el puente usa un cliente MQTT falso en memoria.
"""

import asyncio
import json
from contextlib import asynccontextmanager

import pytest
from fastapi.testclient import TestClient

from yglass_server.app import create_app
from yglass_server.config import Settings
from yglass_server.stt import MockSTT
from yglass_server.telemetry import (
    MqttBridge,
    MqttConfig,
    TelemetryHub,
    load_rules,
    normalize,
    parse_rules,
    topic_matches,
)
from yglass_server.vlm import MockVLM

NOW = 1_765_000_000_000


# ---- normalización ----------------------------------------------------------------------


def test_topic_wildcards():
    assert topic_matches("alertas/#", "alertas/disco/raiz")
    assert topic_matches("alertas/#", "alertas")
    assert topic_matches("a/+/c", "a/b/c")
    assert not topic_matches("a/+/c", "a/b/x/c")
    assert not topic_matches("a/b", "a/b/c")
    assert topic_matches("#", "lo/que/sea")


def test_json_with_all_fields():
    ev = normalize("yglass/backup", json.dumps({"level": "warning", "title": "Backup", "text": "lento", "ts": 1_700_000_000}),
                   now_ms=NOW)
    assert (ev.level, ev.title, ev.text, ev.ts) == ("warn", "Backup", "lento", 1_700_000_000_000)
    assert ev.topic == "yglass/backup"


def test_plain_text_defaults_to_info_and_topic_title():
    ev = normalize("yglass/scripts/deploy", b"Desplegando v2.3", now_ms=NOW)
    assert (ev.level, ev.title, ev.text, ev.ts) == ("info", "deploy", "Desplegando v2.3", NOW)


def test_numbers_and_empty_payloads():
    assert normalize("yglass/metricas/cpu", b"42.5", now_ms=NOW).text == "42,5"
    assert normalize("yglass/metricas/cpu", b"  ", now_ms=NOW) is None  # retained borrado
    assert normalize("x", json.dumps({"value": 71, "unit": "%"}), now_ms=NOW).text == "71%"
    assert normalize("x", json.dumps({"value": 3, "unit": "GB"}), now_ms=NOW).text == "3 GB"
    # Nivel desconocido → info; error/critical → alert.
    assert normalize("x", json.dumps({"level": "rarisimo", "text": "a"})).level == "info"
    assert normalize("x", json.dumps({"level": "CRITICAL", "text": "a"})).level == "alert"


def test_long_texts_are_clipped_for_the_hud():
    ev = normalize("x", json.dumps({"title": "T" * 100, "text": "palabra " * 100}))
    assert len(ev.title) <= 48 and ev.title.endswith("…")
    assert len(ev.text) <= 160 and ev.text.endswith("…")


def test_rules_force_levels_thresholds_and_templates():
    rules = parse_rules({"rules": [
        {"topic": "yglass/alertas/#", "level": "alert"},
        {"topic": "yglass/metricas/cpu", "title": "CPU", "text": "{value:.0f} %", "warn_above": 80, "alert_above": 95},
        {"topic": "yglass/metricas/bateria", "unit": "%", "warn_below": 20, "alert_below": 5},
        {"topic": "yglass/ruido/#", "drop": True},
    ]})
    assert normalize("yglass/alertas/disco", b"Disco lleno", rules).level == "alert"
    # La regla pisa el nivel del mensaje.
    assert normalize("yglass/alertas/x", json.dumps({"level": "info", "text": "a"}), rules).level == "alert"
    cpu = [normalize("yglass/metricas/cpu", str(v).encode(), rules) for v in (40, 85, 97.4)]
    assert [e.level for e in cpu] == ["info", "warn", "alert"]
    assert cpu[2].title == "CPU" and cpu[2].text == "97 %"
    # Plantilla con {value:.0f} y un texto no numérico: se queda el texto original.
    assert normalize("yglass/metricas/cpu", b"sin datos", rules).text == "sin datos"
    bat = normalize("yglass/metricas/bateria", b"4", rules)
    assert (bat.level, bat.text) == ("alert", "4%")
    assert normalize("yglass/ruido/a", b"hola", rules) is None
    # Sin regla que case: nivel del mensaje.
    assert normalize("otra/cosa", b"x", rules).level == "info"


def test_rule_validation_messages():
    with pytest.raises(ValueError, match="falta 'topic'"):
        parse_rules([{"level": "alert"}])
    with pytest.raises(ValueError, match="nivel"):
        parse_rules([{"topic": "a", "level": "rojo"}])
    with pytest.raises(ValueError, match="número"):
        parse_rules([{"topic": "a", "warn_above": "mucho"}])
    with pytest.raises(ValueError, match="desconocidos"):
        parse_rules([{"topic": "a", "levle": "alert"}])


def test_load_rules_from_yaml_and_json(tmp_path):
    pytest.importorskip("yaml")
    y = tmp_path / "reglas.yaml"
    y.write_text("rules:\n  - topic: 'alertas/#'\n    level: alert\n  - topic: metricas/cpu\n    alert_above: 90\n")
    rules = load_rules(y)
    assert [r.topic for r in rules] == ["alertas/#", "metricas/cpu"] and rules[1].alert_above == 90.0
    j = tmp_path / "reglas.json"
    j.write_text(json.dumps([{"topic": "a/#", "level": "warn"}]))
    assert load_rules(j)[0].level == "warn"
    with pytest.raises(ValueError, match="no existe"):
        load_rules(tmp_path / "nada.yaml")


def test_example_rules_file_is_valid():
    pytest.importorskip("yaml")
    from pathlib import Path

    rules = load_rules(Path(__file__).parents[1] / "telemetry_rules.example.yaml")
    assert rules and any(r.level == "alert" for r in rules)


# ---- hub ---------------------------------------------------------------------------------


class Clock:
    def __init__(self) -> None:
        self.t = 1000.0

    def __call__(self) -> float:
        return self.t


def make_hub(**kw):
    clock = Clock()
    hub = TelemetryHub(clock=clock, now_ms=lambda: NOW, **kw)
    sent: list[dict] = []

    async def send(msg):
        sent.append(msg)

    hub.attach(send)
    return hub, clock, sent


def test_rate_limit_keeps_the_latest_per_topic():
    async def scenario():
        hub, clock, sent = make_hub(min_interval_s=0.05)
        await hub.ingest("m/cpu", b"10")  # primero: sale ya
        await hub.ingest("m/cpu", b"20")  # dentro del intervalo: se aplaza…
        await hub.ingest("m/cpu", b"30")  # …y lo sustituye el último
        await hub.ingest("m/disco", b"50")  # otro tópico: no le afecta
        assert [m["text"] for m in sent] == ["10", "50"]
        await asyncio.sleep(0.1)
        assert [m["text"] for m in sent] == ["10", "50", "30"]
        assert hub.status.coalesced == 1 and hub.status.received == 4 and hub.status.sent == 3
        await hub.close()

    asyncio.run(scenario())


def test_pending_alert_is_not_replaced_by_a_lower_level():
    async def scenario():
        rules = parse_rules([{"topic": "m/cpu", "warn_above": 80, "alert_above": 95}])
        hub, clock, sent = make_hub(rules=rules, min_interval_s=0.05)
        await hub.ingest("m/cpu", b"10")
        await hub.ingest("m/cpu", b"99")  # alerta aplazada
        await hub.ingest("m/cpu", b"12")  # info: no pisa la alerta pendiente
        await asyncio.sleep(0.1)
        assert [(m["text"], m["level"]) for m in sent] == [("10", "info"), ("99", "alert")]
        await hub.close()

    asyncio.run(scenario())


def test_rule_interval_overrides_global():
    async def scenario():
        rules = parse_rules([{"topic": "rapido", "min_interval_s": 0}])
        hub, clock, sent = make_hub(rules=rules, min_interval_s=60)
        for v in (b"1", b"2", b"3"):
            await hub.ingest("rapido", v)
        assert [m["text"] for m in sent] == ["1", "2", "3"]

    asyncio.run(scenario())


def test_interval_uses_the_clock():
    async def scenario():
        hub, clock, sent = make_hub(min_interval_s=5)
        await hub.ingest("t", b"a")
        clock.t += 5
        await hub.ingest("t", b"b")  # ya pasaron 5 s: sale sin esperar
        assert [m["text"] for m in sent] == ["a", "b"]

    asyncio.run(scenario())


def test_history_keeps_latest_value_per_topic_and_the_alerts():
    async def scenario():
        rules = parse_rules([{"topic": "alertas/#", "level": "alert"}])
        hub, clock, sent = make_hub(rules=rules, min_interval_s=0, history=4)
        for v in (b"1", b"2", b"3"):
            await hub.ingest("m/cpu", v)
        await hub.ingest("alertas/a", b"A1")
        await hub.ingest("alertas/b", b"A2")
        snap = hub.snapshot_message()
        assert snap["type"] == "telemetry_snapshot"
        assert [e["text"] for e in snap["events"]] == ["3", "A1", "A2"]
        for v in (b"x", b"y", b"z"):  # tres tópicos más: se expulsa lo más antiguo (N = 4)
            await hub.ingest(f"otro/{v.decode()}", v)
        assert [e["text"] for e in hub.snapshot_message()["events"]] == ["A2", "x", "y", "z"]

    asyncio.run(scenario())


def test_a_sustained_alert_updates_the_same_event_instead_of_repeating():
    async def scenario():
        rules = parse_rules([{"topic": "m/cpu", "alert_above": 95}])
        hub, clock, sent = make_hub(rules=rules, min_interval_s=0)
        await hub.ingest("m/cpu", b"97")
        await hub.ingest("m/cpu", b"99")  # sigue alta: misma alerta, valor nuevo
        first, second = sent
        assert first["level"] == second["level"] == "alert" and first["id"] == second["id"]
        assert second["text"] == "99" and "acked" not in second
        assert await hub.ack(first["id"])
        await hub.ingest("m/cpu", b"98")  # sigue alta y ya vista: no vuelve a avisar
        assert sent[-1]["id"] == first["id"] and sent[-1]["acked"] is True
        assert [e["text"] for e in hub.snapshot_message()["events"]] == ["98"]
        await hub.ingest("m/cpu", b"40")  # baja: fin del episodio
        await hub.ingest("m/cpu", b"97")  # vuelve a subir: alerta NUEVA
        assert sent[-2]["level"] == "info" and sent[-1]["id"] != first["id"] and "acked" not in sent[-1]
        snap = hub.snapshot_message()["events"]
        assert [(e["text"], e.get("acked", False)) for e in snap] == [("98", True), ("40", False), ("97", False)]

    asyncio.run(scenario())


def test_ack_marks_alert_and_notifies_everyone():
    async def scenario():
        rules = parse_rules([{"topic": "alertas/#", "level": "alert"}])
        hub, clock, sent = make_hub(rules=rules, min_interval_s=0)
        await hub.ingest("alertas/disco", b"Disco lleno")
        await hub.ingest("info/x", b"hola")
        alert_id, info_id = sent[0]["id"], sent[1]["id"]
        assert "acked" not in sent[0]
        assert await hub.ack(alert_id) is True
        assert sent[-1] == {"type": "telemetry_acked", "id": alert_id}
        assert await hub.ack(alert_id) is False  # ya estaba vista: no se repite
        assert await hub.ack(info_id) is False  # solo las alertas se reconocen
        assert await hub.ack("nope") is False
        snap = hub.snapshot_message()["events"]
        assert snap[0]["acked"] is True and "acked" not in snap[1]

    asyncio.run(scenario())


def test_a_dead_connection_does_not_block_the_rest():
    async def scenario():
        hub = TelemetryHub(min_interval_s=0)
        got = []

        async def broken(msg):
            raise ConnectionError("socket cerrado")

        async def ok(msg):
            got.append(msg)

        hub.attach(broken)
        detach = hub.attach(ok)
        await hub.ingest("t", b"a")
        detach()
        await hub.ingest("t", b"b")
        assert [m["text"] for m in got] == ["a"]
        assert hub.status.clients == 1

    asyncio.run(scenario())


# ---- configuración -----------------------------------------------------------------------


def test_mqtt_url_parsing():
    c = MqttConfig.from_url("mqtt://yo:se%40creta@broker.local", ["a/#", " ", "b"])
    assert (c.host, c.port, c.username, c.password, c.tls, c.topics) == (
        "broker.local", 1883, "yo", "se@creta", False, ("a/#", "b"))
    assert c.describe() == "mqtt://yo@broker.local:1883"  # sin contraseña
    s = MqttConfig.from_url("mqtts://broker:9999", password="x", username="u")
    assert (s.port, s.tls, s.username, s.password) == (9999, True, "u", "x")
    assert MqttConfig.from_url("mqtts://broker").port == 8883
    assert MqttConfig.from_url("mqtt://b", ca_file="/ca.pem").tls is True
    with pytest.raises(ValueError):
        MqttConfig.from_url("http://broker")


def test_settings_from_env(monkeypatch):
    s = Settings.from_env()
    assert s.mqtt_url is None and s.mqtt_topics == ("yglass/#",)
    monkeypatch.setenv("YGLASS_MQTT_URL", "mqtt://localhost:1884")
    monkeypatch.setenv("YGLASS_MQTT_TOPICS", "a/#, b/+/c")
    monkeypatch.setenv("YGLASS_MQTT_INTERVAL_S", "2.5")
    monkeypatch.setenv("YGLASS_TELEMETRY_HISTORY", "10")
    s = Settings.from_env()
    assert (s.mqtt_url, s.mqtt_topics, s.mqtt_interval_s, s.telemetry_history) == (
        "mqtt://localhost:1884", ("a/#", "b/+/c"), 2.5, 10)


# ---- puente MQTT con broker falso --------------------------------------------------------


class FakeMessage:
    def __init__(self, topic, payload):
        self.topic = topic
        self.payload = payload


class FakeBroker:
    """Broker en memoria: cada conexión consume la siguiente 'sesión' de `scripts`.

    Una sesión es una excepción (no se pudo conectar) o una lista de mensajes (tras entregarlos,
    el broker corta la conexión)."""

    def __init__(self, scripts):
        self.scripts = list(scripts)
        self.connections = 0
        self.subscriptions: list[tuple[str, int]] = []
        self.done = asyncio.Event()

    def factory(self, config):
        broker = self

        @asynccontextmanager
        async def connect():
            broker.connections += 1
            step = broker.scripts.pop(0) if broker.scripts else None
            if isinstance(step, Exception):
                raise step

            class Client:
                async def subscribe(self, topic, qos=0):
                    broker.subscriptions.append((topic, qos))

                @property
                def messages(self):
                    async def gen():
                        if step is None:  # sin más guion: conectado y sin mensajes
                            broker.done.set()
                            await asyncio.Event().wait()
                        for topic, payload in step:
                            yield FakeMessage(topic, payload)

                    return gen()

            yield Client()

        return connect()


def test_bridge_reconnects_with_backoff_and_forwards_messages():
    async def scenario():
        hub = TelemetryHub(min_interval_s=0)
        got = []

        async def send(msg):
            got.append(msg)

        hub.attach(send)
        broker = FakeBroker([
            OSError("Connection refused"),
            OSError("Connection refused"),
            [("yglass/a", b"uno"), ("yglass/b", b"dos")],
            [("yglass/a", b"tres")],
        ])
        waits = []

        async def fake_sleep(s):
            waits.append(s)

        config = MqttConfig.from_url("mqtt://broker", ["yglass/#"])
        bridge = MqttBridge(hub, config, client_factory=broker.factory, sleep=fake_sleep)
        task = asyncio.create_task(bridge.run())
        await asyncio.wait_for(broker.done.wait(), 2)
        assert [m["text"] for m in got] == ["uno", "dos", "tres"]
        assert broker.connections == 5 and broker.subscriptions[0] == ("yglass/#", 1)
        # 1 s, 2 s (fallos seguidos); tras conectar, el contador vuelve a empezar: 1 s, 1 s.
        assert [round(w) for w in (w / 0.9 for w in waits)] == [1, 2, 1, 1]
        assert hub.status.connected is True and hub.status.broker == "mqtt://broker:1883"
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        assert hub.status.connected is False

    asyncio.run(scenario())


def test_backoff_is_capped():
    bridge = MqttBridge(TelemetryHub(), MqttConfig.from_url("mqtt://b"), max_delay_s=60)
    assert 48 <= bridge.delay_for(20) <= 60
    assert 0.8 <= bridge.delay_for(1) <= 1.0


# ---- de punta a punta por el WebSocket ---------------------------------------------------


def make_client(hub=None, **overrides):
    settings = Settings(**overrides)
    return TestClient(create_app(settings, stt=MockSTT("hola"), vlm=MockVLM(), telemetry=hub))


def test_without_mqtt_nothing_changes():
    with make_client() as client:
        assert "telemetry" not in client.get("/health").json()
        with client.websocket_connect("/ws") as ws:
            ready = ws.receive_json()
            assert ready["type"] == "ready" and "telemetry" not in ready
            ws.send_text(json.dumps({"type": "telemetry_ack", "id": "x"}))  # se ignora sin error
            ws.send_text(json.dumps({"type": "ping"}))
            assert ws.receive_json() == {"type": "pong"}


def test_snapshot_on_connect_live_events_and_ack_over_websocket():
    rules = parse_rules([{"topic": "yglass/alertas/#", "level": "alert"}])
    hub = TelemetryHub(rules, min_interval_s=0)
    with make_client(hub) as client:
        client.portal.call(hub.ingest, "yglass/metricas/cpu", b"40")
        with client.websocket_connect("/ws") as a, client.websocket_connect("/ws") as b:
            for ws in (a, b):
                ready = ws.receive_json()
                assert ready["telemetry"] is True
                snap = ws.receive_json()
                assert snap["type"] == "telemetry_snapshot"
                assert [(e["title"], e["text"], e["level"]) for e in snap["events"]] == [("cpu", "40", "info")]
            # Llega una alerta: a TODAS las conexiones.
            client.portal.call(hub.ingest, "yglass/alertas/disco", json.dumps({"title": "Disco", "text": "95 %"}))
            ev_a, ev_b = a.receive_json(), b.receive_json()
            assert ev_a == ev_b and ev_a["type"] == "telemetry" and ev_a["level"] == "alert"
            assert set(ev_a) == {"type", "id", "topic", "level", "title", "text", "ts"}
            # a la reconoce → las dos se enteran.
            a.send_text(json.dumps({"type": "telemetry_ack", "id": ev_a["id"]}))
            assert a.receive_json() == {"type": "telemetry_acked", "id": ev_a["id"]}
            assert b.receive_json() == {"type": "telemetry_acked", "id": ev_a["id"]}
        assert client.get("/health").json()["telemetry"]["clients"] == 0
        # Una conexión nueva recibe la alerta ya marcada como vista.
        with client.websocket_connect("/ws") as c:
            c.receive_json()
            events = c.receive_json()["events"]
            assert events[-1]["acked"] is True


def test_mqtt_url_starts_the_bridge(tmp_path):
    rules = tmp_path / "r.json"
    rules.write_text(json.dumps([{"topic": "yglass/alertas/#", "level": "alert"}]))
    broker = FakeBroker([[("yglass/alertas/x", b"fuego")]])
    settings = Settings(mqtt_url="mqtt://broker:1884", mqtt_rules=str(rules), mqtt_interval_s=0)
    app = create_app(settings, stt=MockSTT("hola"), vlm=MockVLM(), mqtt_client_factory=broker.factory)
    with TestClient(app) as client:
        client.portal.call(lambda: asyncio.wait_for(broker.done.wait(), 2))
        health = client.get("/health").json()["telemetry"]
        assert health["broker"] == "mqtt://broker:1884" and health["sent"] == 1
        with client.websocket_connect("/ws") as ws:
            ws.receive_json()
            (event,) = ws.receive_json()["events"]
            assert (event["level"], event["text"]) == ("alert", "fuego")
