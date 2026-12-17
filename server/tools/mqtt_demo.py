"""Publicador MQTT de ejemplo para el HUD de telemetría (demo y pruebas).

Simula una pequeña infraestructura bajo `<prefijo>/` (por defecto `yglass/`):

- `metricas/cpu`           número (%), cada 2 s; de vez en cuando un pico de varias muestras
                           (> 95 → una sola alerta por regla, que se actualiza mientras dura)
- `metricas/disco/raiz`    número (%), cada 10 s, sube poco a poco (> 85 → warn)
- `scripts/backup`         JSON {level, title, text}: inicio → progreso → fin (o error), en bucle
- `alertas/<servicio>`     JSON {title, text} cada ~40 s (→ alert por la regla `alertas/#`)

Los niveles los deciden las reglas de `server/telemetry_rules.example.yaml`; el script solo
publica valores. Las métricas se publican con `retain`, así el servidor tiene el último valor
nada más (re)conectarse.

Uso (con Mosquitto en localhost:1883 y el extra instalado: `uv sync --extra mqtt`):

    uv run python tools/mqtt_demo.py                       # demo continua
    uv run python tools/mqtt_demo.py --fast                # todo 4× más rápido
    uv run python tools/mqtt_demo.py --alert "Disco lleno" # publica una alerta y sale
    uv run python tools/mqtt_demo.py --once                # una ronda de cada cosa y sale
"""

from __future__ import annotations

import argparse
import asyncio
import json
import random
import time

import aiomqtt

from yglass_server.telemetry import MqttConfig

ALERTS = [
    ("nginx caído", "web-2 no responde en :443"),
    ("Disco /var al 96 %", "db-1: quedan 2 GB libres"),
    ("Certificado caduca", "api.ejemplo.com en 3 días"),
    ("Temperatura alta", "rack B: 41 °C"),
]


class Demo:
    def __init__(self, client: aiomqtt.Client, prefix: str, speed: float) -> None:
        self.client = client
        self.prefix = prefix.rstrip("/")
        self.speed = speed
        self.cpu = 35.0
        self.spike = 0
        self.disk = 78.0

    async def pub(self, topic: str, payload: object, *, retain: bool = False) -> None:
        data = payload if isinstance(payload, str) else json.dumps(payload, ensure_ascii=False)
        await self.client.publish(f"{self.prefix}/{topic}", data, qos=1, retain=retain)
        print(f"{time.strftime('%H:%M:%S')} → {self.prefix}/{topic}: {data}", flush=True)

    async def sleep(self, seconds: float) -> None:
        await asyncio.sleep(seconds / self.speed)

    # -- métricas --

    async def cpu_once(self) -> None:
        if self.spike == 0 and random.random() < 0.03:
            self.spike = random.randint(3, 6)  # pico de unas muestras: UNA alerta por umbral
        if self.spike:
            self.spike -= 1
            value = random.uniform(96, 99.5)
        else:
            self.cpu = min(90.0, max(5.0, self.cpu + random.uniform(-8, 8)))
            value = self.cpu
        await self.pub("metricas/cpu", f"{value:.1f}", retain=True)

    async def disk_once(self) -> None:
        self.disk = self.disk + random.uniform(0.2, 1.5)
        if self.disk > 93:
            self.disk = 74.0  # "limpieza"
        await self.pub("metricas/disco/raiz", f"{self.disk:.1f}", retain=True)

    async def metrics(self) -> None:
        tick = 0
        while True:
            await self.cpu_once()
            if tick % 5 == 0:
                await self.disk_once()
            tick += 1
            await self.sleep(2)

    # -- script remoto --

    async def script_run(self, run: int) -> None:
        title = "backup nocturno"
        await self.pub("scripts/backup", {"level": "info", "title": title, "text": f"inicio (ejecución {run})"})
        fail_at = 70 if run % 2 == 0 else None
        for pct in range(10, 101, 15):
            await self.sleep(3)
            if fail_at is not None and pct >= fail_at:
                await self.pub("scripts/backup", {"level": "alert", "title": f"{title}: error",
                                                  "text": f"rsync salió con código 23 al {pct} %"})
                return
            await self.pub("scripts/backup", {"level": "info", "title": title, "text": f"progreso {min(pct, 100)} %"})
        await self.sleep(2)
        await self.pub("scripts/backup", {"level": "info", "title": title, "text": "fin OK · 12,4 GB en 21 s"})

    async def scripts(self) -> None:
        run = 1
        while True:
            await self.script_run(run)
            run += 1
            await self.sleep(20)

    # -- alertas --

    async def alert(self, title: str, text: str = "") -> None:
        slug = title.split()[0].lower()
        await self.pub(f"alertas/{slug}", {"title": title, "text": text})

    async def alerts(self) -> None:
        i = 0
        await self.sleep(15)
        while True:
            await self.alert(*ALERTS[i % len(ALERTS)])
            i += 1
            await self.sleep(40)


async def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--url", default="mqtt://localhost:1883", help="broker (mqtt:// o mqtts://, con usuario:clave@)")
    ap.add_argument("--prefix", default="yglass", help="prefijo de los tópicos (por defecto: yglass)")
    ap.add_argument("--fast", action="store_true", help="todo 4× más rápido")
    ap.add_argument("--once", action="store_true", help="una ronda de cada cosa (sin esperas largas) y salir")
    ap.add_argument("--alert", metavar="TÍTULO", help="publicar solo esta alerta y salir")
    ap.add_argument("--text", default="", help="texto de la alerta de --alert")
    ap.add_argument("--duration", type=float, default=0, help="parar a los N segundos (0 = nunca)")
    args = ap.parse_args()

    cfg = MqttConfig.from_url(args.url)
    async with aiomqtt.Client(cfg.host, cfg.port, username=cfg.username, password=cfg.password,
                              identifier=f"yglass-demo-{random.randrange(1 << 16):04x}") as client:
        demo = Demo(client, args.prefix, 4.0 if args.fast else 1.0)
        if args.alert:
            await demo.alert(args.alert, args.text)
            return
        if args.once:
            demo.speed = 20.0
            await demo.cpu_once()
            await demo.disk_once()
            await demo.script_run(1)
            await demo.alert(*ALERTS[0])
            return
        tasks = [asyncio.create_task(c) for c in (demo.metrics(), demo.scripts(), demo.alerts())]
        try:
            if args.duration:
                await asyncio.sleep(args.duration)
            else:
                await asyncio.gather(*tasks)
        finally:
            for t in tasks:
                t.cancel()


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        pass
