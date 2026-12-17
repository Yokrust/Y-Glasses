"""HUD pasivo de telemetría: MQTT → evento `telemetry` para todas las gafas conectadas.

Las gafas no hablan MQTT. El servidor se suscribe a los tópicos de `YGLASS_MQTT_TOPICS`,
normaliza cada mensaje en un evento `{id, topic, level, title, text, ts}` y lo reenvía por el
WebSocket de siempre a TODAS las sesiones (ver docs/protocolo.md, «Telemetría»).

Piezas (cada una se prueba por separado, sin broker real):

- `normalize()`: payload MQTT (JSON, número o texto) + reglas por tópico → `TelemetryEvent`.
- `load_rules()`: reglas en YAML o JSON (`alertas/#` → `alert`, umbrales numéricos…).
- `TelemetryHub`: limita la frecuencia por tópico (1 cada `min_interval_s`, se queda con el
  último y nunca deja que un aviso menor pise una alerta pendiente), guarda los últimos N
  eventos para el `telemetry_snapshot` de cada conexión nueva y gestiona `telemetry_ack`.
- `MqttBridge`: cliente MQTT asíncrono (aiomqtt, extra opcional `mqtt`) con reconexión y
  backoff exponencial. El cliente se inyecta, así que los tests usan un broker falso.

Sin `YGLASS_MQTT_URL` no se crea nada de esto y el servidor se comporta exactamente igual.
"""

from __future__ import annotations

import asyncio
import json
import logging
import math
import random
import ssl
import time
import uuid
from collections import OrderedDict
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Any, AsyncContextManager, Awaitable, Callable, Iterable, Protocol
from urllib.parse import unquote, urlsplit

log = logging.getLogger(__name__)

LEVELS = ("info", "warn", "alert")
_RANK = {level: i for i, level in enumerate(LEVELS)}
_ALIASES = {
    "info": "info", "information": "info", "ok": "info", "debug": "info", "notice": "info",
    "warn": "warn", "warning": "warn",
    "alert": "alert", "alarm": "alert", "error": "alert", "err": "alert", "critical": "alert",
    "crit": "alert", "fatal": "alert", "emergency": "alert",
}
MAX_TITLE = 48  # el HUD tiene ~34 caracteres por línea: título en 1 línea
MAX_TEXT = 160  # y el texto en 2-3
DEFAULT_TOPICS = ("yglass/#",)
DEFAULT_MIN_INTERVAL_S = 5.0
DEFAULT_HISTORY = 50
SEND_TIMEOUT_S = 2.0
_MAX_TOPIC_STATES = 2_000

SendJson = Callable[[dict[str, Any]], Awaitable[None]]


def parse_level(value: Any) -> str | None:
    """'warning' → 'warn', 'critical' → 'alert'…; None si no es un nivel conocido."""
    if not isinstance(value, str):
        return None
    return _ALIASES.get(value.strip().lower())


def topic_matches(pattern: str, topic: str) -> bool:
    """Comodines de MQTT: `+` = un nivel, `#` (al final) = cualquier cosa, también nada."""
    p_parts, t_parts = pattern.split("/"), topic.split("/")
    for i, p in enumerate(p_parts):
        if p == "#":
            return True
        if i >= len(t_parts):
            return False
        if p != "+" and p != t_parts[i]:
            return False
    return len(p_parts) == len(t_parts)


# ---- reglas ------------------------------------------------------------------------------


@dataclass(frozen=True)
class Rule:
    """Cómo tratar los mensajes de los tópicos que casan con `topic` (gana la primera regla).

    - `level`: nivel fijo para este tópico (pisa el del mensaje).
    - `warn_above` / `alert_above` / `warn_below` / `alert_below`: umbrales para un valor numérico
      (payload que es un número, o campo `value` del JSON). Si hay valor, deciden el nivel.
    - `title` / `text`: plantillas con `{topic}`, `{last}` (último nivel del tópico),
      `{value}`, `{unit}` y `{text}` (el texto original). P. ej. `"{value:.0f} {unit}"`.
    - `unit`: unidad que se añade al valor en el texto por defecto.
    - `min_interval_s`: límite de frecuencia propio (por defecto, el global).
    - `drop: true`: ignorar estos mensajes.
    """

    topic: str
    level: str | None = None
    title: str | None = None
    text: str | None = None
    unit: str = ""
    warn_above: float | None = None
    alert_above: float | None = None
    warn_below: float | None = None
    alert_below: float | None = None
    min_interval_s: float | None = None
    drop: bool = False

    @property
    def has_thresholds(self) -> bool:
        return any(v is not None for v in (self.warn_above, self.alert_above, self.warn_below, self.alert_below))

    def level_for(self, value: float) -> str:
        if (self.alert_above is not None and value >= self.alert_above) or (
            self.alert_below is not None and value <= self.alert_below
        ):
            return "alert"
        if (self.warn_above is not None and value >= self.warn_above) or (
            self.warn_below is not None and value <= self.warn_below
        ):
            return "warn"
        return "info"


_RULE_FIELDS = {f for f in Rule.__dataclass_fields__}
_NUMERIC_FIELDS = ("warn_above", "alert_above", "warn_below", "alert_below", "min_interval_s")


def parse_rules(data: Any) -> list[Rule]:
    """Lista de reglas (o `{"rules": [...]}`) → [Rule]. Lanza ValueError con un mensaje claro."""
    if isinstance(data, dict):
        data = data.get("rules")
    if data is None:
        return []
    if not isinstance(data, list):
        raise ValueError("las reglas deben ser una lista (o un objeto con la clave 'rules')")
    rules = []
    for i, raw in enumerate(data, start=1):
        if not isinstance(raw, dict):
            raise ValueError(f"regla {i}: debe ser un objeto")
        unknown = set(raw) - _RULE_FIELDS
        if unknown:
            raise ValueError(f"regla {i}: campos desconocidos {sorted(unknown)}")
        topic = raw.get("topic")
        if not isinstance(topic, str) or not topic.strip():
            raise ValueError(f"regla {i}: falta 'topic'")
        values = dict(raw, topic=topic.strip())
        if raw.get("level") is not None:
            level = parse_level(raw["level"])
            if level is None:
                raise ValueError(f"regla {i}: nivel {raw['level']!r} no válido (usa {' | '.join(LEVELS)})")
            values["level"] = level
        for name in _NUMERIC_FIELDS:
            if values.get(name) is not None:
                try:
                    values[name] = float(values[name])
                except (TypeError, ValueError):
                    raise ValueError(f"regla {i}: '{name}' debe ser un número") from None
        for name in ("title", "text", "unit"):
            if values.get(name) is not None:
                values[name] = str(values[name])
        values["unit"] = values.get("unit") or ""
        values["drop"] = bool(values.get("drop", False))
        rules.append(Rule(**values))
    return rules


def load_rules(path: str | Path) -> list[Rule]:
    """Lee las reglas de un archivo `.yaml` / `.yml` (necesita PyYAML) o `.json`."""
    p = Path(path).expanduser()
    if not p.is_file():
        raise ValueError(f"no existe el archivo de reglas {p}")
    text = p.read_text(encoding="utf-8")
    if p.suffix.lower() in (".yaml", ".yml"):
        try:
            import yaml
        except ImportError:  # pragma: no cover - PyYAML viene con uvicorn[standard] y con el extra mqtt
            raise ValueError("para reglas en YAML instala PyYAML (uv sync --extra mqtt) o usa JSON") from None
        data = yaml.safe_load(text)
    else:
        data = json.loads(text)
    try:
        return parse_rules(data)
    except ValueError as exc:
        raise ValueError(f"{p}: {exc}") from None


def rule_for(topic: str, rules: Iterable[Rule]) -> Rule | None:
    return next((r for r in rules if topic_matches(r.topic, topic)), None)


# ---- normalización -----------------------------------------------------------------------


@dataclass
class TelemetryEvent:
    id: str
    topic: str
    level: str
    title: str
    text: str
    ts: int  # ms desde epoch (UTC)
    acked: bool = False

    def to_wire(self) -> dict[str, Any]:
        d = asdict(self)
        if not self.acked:
            del d["acked"]  # solo aparece si es true: alerta ya vista (snapshot o alerta que sigue)
        return d

    def message(self) -> dict[str, Any]:
        return {"type": "telemetry", **self.to_wire()}


class _Template(dict):
    def __missing__(self, key: str) -> str:
        return "{" + key + "}"


def _render(template: str, values: dict[str, Any]) -> str | None:
    try:
        return template.format_map(_Template(values))
    except (ValueError, TypeError, IndexError, KeyError):
        return None  # p. ej. "{value:.0f}" sin valor numérico: se usa el texto por defecto


def _number(value: Any) -> float | None:
    if isinstance(value, bool):
        return None
    if isinstance(value, (int, float)):
        return float(value) if math.isfinite(value) else None
    if isinstance(value, str):
        try:
            n = float(value.strip().replace(",", "."))
        except ValueError:
            return None
        return n if math.isfinite(n) else None
    return None


def _fmt_number(value: float) -> str:
    if value == int(value) and abs(value) < 1e15:
        return str(int(value))
    return f"{value:.1f}".replace(".", ",")


def _clip(text: str, limit: int) -> str:
    text = " ".join(text.split())
    return text if len(text) <= limit else text[: limit - 1].rstrip() + "…"


def _timestamp_ms(value: Any, now_ms: int) -> int:
    n = _number(value)
    if n is None or n <= 0:
        return now_ms
    return int(n) if n > 1e11 else int(n * 1000)  # admite segundos o milisegundos


def normalize(topic: str, payload: bytes | str, rules: Iterable[Rule] = (), now_ms: int | None = None,
              rule: Rule | None = None) -> TelemetryEvent | None:
    """Convierte un mensaje MQTT en un evento (con `id` vacío: lo pone el hub al emitirlo).

    Acepta:
    - JSON objeto con `level`, `title`, `text` (o `message` / `msg`), `value`, `unit`, `ts`;
    - JSON número o texto, o texto plano (un número se trata como `value`).
    Devuelve None si el mensaje está vacío (p. ej. un retained borrado) o una regla lo descarta.
    """
    now_ms = int(time.time() * 1000) if now_ms is None else now_ms
    rule = rule if rule is not None else rule_for(topic, rules)
    if rule is not None and rule.drop:
        return None
    raw = payload.decode("utf-8", errors="replace") if isinstance(payload, (bytes, bytearray)) else str(payload)
    raw = raw.strip()
    if not raw:
        return None

    level: str | None = None
    title: str | None = None
    text: str | None = None
    unit = rule.unit if rule else ""
    value: float | None = None
    ts = now_ms
    try:
        data: Any = json.loads(raw)
    except ValueError:
        data = raw
    if isinstance(data, dict):
        level = parse_level(data.get("level") or data.get("severity"))
        title = _str_or_none(data.get("title"))
        text = _str_or_none(next((data[k] for k in ("text", "message", "msg", "status") if data.get(k) is not None), None))
        value = _number(data.get("value"))
        unit = _str_or_none(data.get("unit")) or unit
        ts = _timestamp_ms(data.get("ts"), now_ms)
    elif isinstance(data, (int, float)) and not isinstance(data, bool):
        value = _number(data)
    elif isinstance(data, str):
        value = _number(data)
        if value is None:
            text = data
    else:  # lista, true/null…: se muestra tal cual
        text = raw

    last = topic.rstrip("/").rsplit("/", 1)[-1] or topic
    if text is None and value is not None:
        text = f"{_fmt_number(value)}{(' ' + unit) if unit and unit != '%' else unit}"
    values = {"topic": topic, "last": last, "value": value if value is not None else "", "unit": unit,
              "text": text or ""}
    if rule and rule.title:
        title = _render(rule.title, values) or title
    if rule and rule.text:
        text = _render(rule.text, values) or text

    if rule and rule.level:
        level = rule.level
    if rule and rule.has_thresholds and value is not None:
        level = rule.level_for(value)

    title = _clip(title or last, MAX_TITLE)
    text = _clip(text or "", MAX_TEXT)
    return TelemetryEvent(id="", topic=topic, level=level or "info", title=title, text=text, ts=ts)


def _str_or_none(value: Any) -> str | None:
    if value is None or isinstance(value, (dict, list)):
        return None
    s = str(value).strip()
    return s or None


# ---- hub: frecuencia, historial, reenvío y acks -------------------------------------------


@dataclass
class _TopicState:
    last_sent: float | None = None
    pending: TelemetryEvent | None = None
    task: asyncio.Task | None = None


@dataclass
class TelemetryStatus:
    """Lo que `/health` cuenta de la telemetría."""

    broker: str = ""
    topics: tuple[str, ...] = ()
    connected: bool = False
    received: int = 0
    sent: int = 0
    coalesced: int = 0
    last_error: str | None = None
    clients: int = 0


class TelemetryHub:
    """Recibe mensajes (del puente MQTT o de un test), los normaliza, limita y reenvía.

    `attach(send)` registra una conexión; `snapshot_message()` es lo que se le envía al conectar.
    Todo ocurre en el bucle de asyncio del servidor (no es thread-safe ni lo necesita).
    """

    def __init__(
        self,
        rules: Iterable[Rule] = (),
        *,
        min_interval_s: float = DEFAULT_MIN_INTERVAL_S,
        history: int = DEFAULT_HISTORY,
        clock: Callable[[], float] = time.monotonic,
        now_ms: Callable[[], int] = lambda: int(time.time() * 1000),
    ) -> None:
        self.rules = list(rules)
        self.min_interval_s = max(0.0, min_interval_s)
        self.history = max(1, history)
        self._clock = clock
        self._now_ms = now_ms
        self._subs: dict[int, SendJson] = {}
        self._next_sub = 0
        self._events: OrderedDict[str, TelemetryEvent] = OrderedDict()  # id → evento, del más antiguo
        self._latest: dict[str, str] = {}  # tópico → id del último evento no-alerta guardado
        self._active_alert: dict[str, str] = {}  # tópico → id de su alerta en curso
        self._topics: dict[str, _TopicState] = {}
        self.status = TelemetryStatus()

    # -- conexiones --

    def attach(self, send: SendJson) -> Callable[[], None]:
        """Registra una conexión; devuelve la función que la da de baja."""
        key = self._next_sub
        self._next_sub += 1
        self._subs[key] = send
        self.status.clients = len(self._subs)

        def detach() -> None:
            self._subs.pop(key, None)
            self.status.clients = len(self._subs)

        return detach

    def snapshot_message(self) -> dict[str, Any]:
        return {"type": "telemetry_snapshot", "events": [e.to_wire() for e in self._events.values()]}

    @property
    def events(self) -> list[TelemetryEvent]:
        return list(self._events.values())

    # -- entrada --

    async def ingest(self, topic: str, payload: bytes | str) -> None:
        """Un mensaje recibido en `topic`. Se emite ya o se aplaza según el límite del tópico."""
        self.status.received += 1
        rule = rule_for(topic, self.rules)
        event = normalize(topic, payload, now_ms=self._now_ms(), rule=rule)
        if event is None:
            return
        interval = rule.min_interval_s if rule and rule.min_interval_s is not None else self.min_interval_s
        st = self._topics.get(topic)
        if st is None:
            self._prune_topic_states()
            st = self._topics[topic] = _TopicState()
        now = self._clock()
        if st.pending is None and (st.last_sent is None or now - st.last_sent >= interval):
            st.last_sent = now
            await self._emit(event)
            return
        if st.pending is not None:
            self.status.coalesced += 1
        st.pending = _prefer(st.pending, event)
        if st.task is None:
            delay = max(0.0, (st.last_sent or now) + interval - now)
            st.task = asyncio.create_task(self._flush_later(topic, st, delay))

    async def ack(self, event_id: str) -> bool:
        """Marca una alerta como vista y avisa a todas las conexiones (`telemetry_acked`)."""
        event = self._events.get(event_id)
        if event is None or event.level != "alert" or event.acked:
            return False
        event.acked = True
        await self._broadcast({"type": "telemetry_acked", "id": event_id})
        return True

    async def close(self) -> None:
        tasks = [st.task for st in self._topics.values() if st.task]
        for t in tasks:
            t.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)
        self._topics.clear()

    # -- internos --

    async def _flush_later(self, topic: str, st: _TopicState, delay: float) -> None:
        try:
            await asyncio.sleep(delay)
        finally:
            st.task = None
        event, st.pending = st.pending, None
        if event is not None:
            st.last_sent = self._clock()
            await self._emit(event)

    async def _emit(self, event: TelemetryEvent) -> None:
        # Una alerta que sigue activa (el evento anterior del tópico también era alerta) no es
        # una alerta nueva: actualiza la misma (mismo id; si ya estaba vista, sigue vista). Así una
        # CPU que se queda por encima del umbral avisa una vez, no cada 5 s.
        active = self._active_alert.get(event.topic) if event.level == "alert" else None
        previous = self._events.pop(active, None) if active else None
        if previous is not None:
            event.id, event.acked = previous.id, previous.acked
        else:
            event.id = uuid.uuid4().hex[:12]
        if event.level == "alert":
            self._active_alert[event.topic] = event.id
        else:
            self._active_alert.pop(event.topic, None)  # el episodio de alerta ha terminado
        self._store(event)
        self.status.sent += 1
        log.debug("telemetría %s [%s] %s: %s", event.topic, event.level, event.title, event.text)
        await self._broadcast(event.message())

    def _store(self, event: TelemetryEvent) -> None:
        if event.level != "alert":
            # Del mismo tópico solo interesa el último valor (las alertas se guardan todas).
            old = self._latest.pop(event.topic, None)
            if old is not None:
                self._events.pop(old, None)
            self._latest[event.topic] = event.id
        self._events[event.id] = event  # al final: es el más reciente
        while len(self._events) > self.history:
            old_id, old = self._events.popitem(last=False)
            if self._latest.get(old.topic) == old_id:
                del self._latest[old.topic]

    async def _broadcast(self, msg: dict[str, Any]) -> None:
        subs = list(self._subs.values())
        if subs:
            await asyncio.gather(*(_send_quietly(s, msg) for s in subs))

    def _prune_topic_states(self) -> None:
        if len(self._topics) < _MAX_TOPIC_STATES:
            return
        for topic in [t for t, st in self._topics.items() if st.task is None]:
            del self._topics[topic]


def _prefer(pending: TelemetryEvent | None, new: TelemetryEvent) -> TelemetryEvent:
    """Al agrupar mensajes de un tópico se queda el último, salvo que rebaje el nivel pendiente:
    una alerta aplazada no se pierde porque detrás llegue un `info` del mismo tópico."""
    if pending is None or _RANK[new.level] >= _RANK[pending.level]:
        return new
    return pending


async def _send_quietly(send: SendJson, msg: dict[str, Any]) -> None:
    try:
        await asyncio.wait_for(send(msg), SEND_TIMEOUT_S)
    except asyncio.CancelledError:
        raise
    except Exception as exc:  # una conexión muerta no debe frenar al resto
        log.debug("no se pudo enviar telemetría a una conexión: %s", exc)


# ---- puente MQTT -------------------------------------------------------------------------


@dataclass(frozen=True)
class MqttConfig:
    host: str
    port: int = 1883
    username: str | None = None
    password: str | None = None
    tls: bool = False
    ca_file: str | None = None
    topics: tuple[str, ...] = DEFAULT_TOPICS
    client_id: str | None = None
    keepalive: int = 30

    @classmethod
    def from_url(
        cls,
        url: str,
        topics: Iterable[str] = DEFAULT_TOPICS,
        *,
        username: str | None = None,
        password: str | None = None,
        ca_file: str | None = None,
        client_id: str | None = None,
    ) -> "MqttConfig":
        """`mqtt://[usuario[:contraseña]@]host[:puerto]` (1883) o `mqtts://…` (TLS, 8883).

        `username` / `password` (de YGLASS_MQTT_USERNAME / _PASSWORD) pisan los de la URL, para no
        tener que escribir la contraseña en ella."""
        parts = urlsplit(url.strip())
        scheme = parts.scheme.lower()
        if scheme not in ("mqtt", "mqtts", "tcp", "ssl", "tls"):
            raise ValueError(f"YGLASS_MQTT_URL: esquema {parts.scheme!r} no válido (usa mqtt:// o mqtts://)")
        if not parts.hostname:
            raise ValueError("YGLASS_MQTT_URL: falta el host")
        tls = scheme in ("mqtts", "ssl", "tls") or ca_file is not None
        try:
            port = parts.port or (8883 if tls else 1883)
        except ValueError:
            raise ValueError("YGLASS_MQTT_URL: puerto no válido") from None
        clean_topics = tuple(t.strip() for t in topics if t and t.strip()) or DEFAULT_TOPICS
        return cls(
            host=parts.hostname,
            port=port,
            username=username or (unquote(parts.username) if parts.username else None),
            password=password or (unquote(parts.password) if parts.password else None),
            tls=tls,
            ca_file=ca_file,
            topics=clean_topics,
            client_id=client_id,
        )

    def describe(self) -> str:
        """URL sin contraseña, para logs y /health."""
        user = f"{self.username}@" if self.username else ""
        return f"{'mqtts' if self.tls else 'mqtt'}://{user}{self.host}:{self.port}"


class MqttMessage(Protocol):
    topic: Any  # str o aiomqtt.Topic (con .value)
    payload: Any


class MqttClient(Protocol):
    async def subscribe(self, topic: str, qos: int = ...) -> Any: ...

    @property
    def messages(self) -> Any: ...  # iterador asíncrono de MqttMessage


ClientFactory = Callable[[MqttConfig], AsyncContextManager[MqttClient]]


def aiomqtt_factory(config: MqttConfig) -> AsyncContextManager[MqttClient]:
    """Cliente real (aiomqtt). Import perezoso: sin el extra `mqtt` el resto funciona."""
    import aiomqtt

    tls_context = ssl.create_default_context(cafile=config.ca_file) if config.tls else None
    return aiomqtt.Client(
        config.host,
        config.port,
        username=config.username,
        password=config.password,
        identifier=config.client_id,
        tls_context=tls_context,
        keepalive=config.keepalive,
        timeout=10,
    )


class MqttBridge:
    """Mantiene la suscripción MQTT viva y pasa cada mensaje al hub.

    Si el broker cae (o no está al arrancar), reintenta con backoff exponencial con algo de azar:
    1 s, 2 s, 4 s… hasta `max_delay_s`. El contador vuelve a 0 en cuanto se conecta."""

    def __init__(
        self,
        hub: TelemetryHub,
        config: MqttConfig,
        *,
        client_factory: ClientFactory | None = None,
        base_delay_s: float = 1.0,
        max_delay_s: float = 60.0,
        sleep: Callable[[float], Awaitable[None]] = asyncio.sleep,
    ) -> None:
        self.hub = hub
        self.config = config
        self._factory = client_factory or aiomqtt_factory
        self.base_delay_s = base_delay_s
        self.max_delay_s = max_delay_s
        self._sleep = sleep
        self.attempt = 0
        hub.status.broker = config.describe()
        hub.status.topics = config.topics

    def delay_for(self, attempt: int) -> float:
        base = min(self.max_delay_s, self.base_delay_s * 2 ** max(0, attempt - 1))
        return base * random.uniform(0.8, 1.0)

    async def run(self) -> None:
        """Bucle infinito (hasta que se cancela la tarea)."""
        status = self.hub.status
        while True:
            try:
                async with self._factory(self.config) as client:
                    for topic in self.config.topics:
                        await client.subscribe(topic, qos=1)
                    self.attempt = 0
                    status.connected = True
                    status.last_error = None
                    log.info("MQTT conectado a %s · tópicos %s", self.config.describe(), ", ".join(self.config.topics))
                    async for message in client.messages:
                        topic = getattr(message.topic, "value", message.topic)
                        await self.hub.ingest(str(topic), message.payload or b"")
                raise ConnectionError("el broker cerró la conexión")
            except asyncio.CancelledError:
                status.connected = False
                raise
            except ImportError:
                status.connected = False
                status.last_error = "falta aiomqtt: instala el extra con `uv sync --extra mqtt`"
                log.error("Telemetría MQTT desactivada: %s", status.last_error)
                return
            except Exception as exc:
                was_connected, status.connected = status.connected, False
                status.last_error = str(exc) or exc.__class__.__name__
                self.attempt += 1
                wait = self.delay_for(self.attempt)
                (log.warning if was_connected or self.attempt == 1 else log.info)(
                    "MQTT %s: %s · reintento %d en %.1f s", self.config.describe(), status.last_error,
                    self.attempt, wait,
                )
                await self._sleep(wait)


def build_telemetry(
    settings: Any, hub: TelemetryHub | None = None, client_factory: ClientFactory | None = None
) -> tuple[TelemetryHub | None, MqttBridge | None]:
    """Hub y puente a partir de la configuración (`Settings`). Sin `mqtt_url` → (hub, None):
    None si no se pasó un hub (todo desactivado), o el hub dado (tests) sin puente."""
    if not settings.mqtt_url:
        return hub, None
    rules = load_rules(settings.mqtt_rules) if settings.mqtt_rules else []
    hub = hub or TelemetryHub(rules, min_interval_s=settings.mqtt_interval_s, history=settings.telemetry_history)
    config = MqttConfig.from_url(
        settings.mqtt_url,
        settings.mqtt_topics,
        username=settings.mqtt_username,
        password=settings.mqtt_password,
        ca_file=settings.mqtt_ca_file,
        client_id=f"yglass-server-{uuid.uuid4().hex[:6]}",
    )
    log.info("Telemetría: %s · tópicos %s · %d reglas · 1 mensaje/%.0f s por tópico",
             config.describe(), ", ".join(config.topics), len(hub.rules), hub.min_interval_s)
    return hub, MqttBridge(hub, config, client_factory=client_factory)
