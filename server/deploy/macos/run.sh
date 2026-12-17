#!/bin/sh
# Envoltorio que lanza el LaunchAgent: limita el tamaño del log y después ejecuta el servidor.
#
#   /bin/sh run.sh <uv> run [--extra …] yglass-server
#
# launchd abre YGLASS_LOG_FILE en modo "append" (StandardOutPath/StandardErrorPath) y no lo
# rota nunca. Aquí se hace "copytruncate": si pasa de YGLASS_LOG_MAX_BYTES se copia a .1
# (.1 → .2 …, se guardan YGLASS_LOG_KEEP) y se vacía el original. Se comprueba al arrancar y
# cada minuto mientras el servidor sigue vivo. Sin YGLASS_LOG_FILE no rota nada.
#
# `exec` deja a uv con el mismo PID que vigila launchd: la señal de parada (SIGTERM) le llega
# directamente y uv la reenvía al proceso de Python.
set -u

LOG=${YGLASS_LOG_FILE:-}
MAX=${YGLASS_LOG_MAX_BYTES:-10485760} # 10 MiB
KEEP=${YGLASS_LOG_KEEP:-3}

rotate() {
    [ -f "$LOG" ] || return 0
    size=$(wc -c <"$LOG" 2>/dev/null | tr -d ' ') || return 0
    [ "${size:-0}" -gt "$MAX" ] || return 0
    i=$KEEP
    while [ "$i" -gt 1 ]; do
        prev=$((i - 1))
        [ -f "$LOG.$prev" ] && mv -f "$LOG.$prev" "$LOG.$i"
        i=$prev
    done
    cp -p "$LOG" "$LOG.1" && : >"$LOG"
    echo "$(date '+%Y-%m-%d %H:%M:%S') run.sh: log rotado (${size} bytes → $LOG.1)" >>"$LOG"
}

if [ -n "$LOG" ]; then
    rotate
    main=$$
    # Vigilante en segundo plano: termina solo cuando el servidor (este PID tras el exec) ya no
    # existe; launchd además mata el grupo de procesos al parar el servicio.
    (
        while sleep 60; do
            kill -0 "$main" 2>/dev/null || exit 0
            rotate
        done
    ) </dev/null &
fi

[ "$#" -gt 0 ] || { echo "run.sh: falta el comando a ejecutar" >&2; exit 64; }
exec "$@"
