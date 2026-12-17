#!/bin/bash
# Estado del LaunchAgent del servidor Y-Glasses: si está cargado, PID y último código de
# salida, últimas líneas del log y respuesta de /health.
#
#   deploy/macos/status.sh [-n LÍNEAS] [-f]
#
#   -n LÍNEAS   Líneas del log que se muestran (20 por defecto).
#   -f          Después, sigue el log (tail -f).
#
# Sale con 0 si /health responde y con 1 si no.
set -uo pipefail

# shellcheck source=common.sh
. "$(dirname "${BASH_SOURCE[0]}")/common.sh"

LINES=20 FOLLOW=0
while [ $# -gt 0 ]; do
    case $1 in
        -n) LINES=${2:?-n necesita un número}; shift ;;
        -f) FOLLOW=1 ;;
        -h | --help) awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "$0"; exit 0 ;;
        *) die "opción desconocida: $1 (ver --help)" ;;
    esac
    shift
done

say "== Servicio $SERVICE"
if [ -f "$PLIST_DST" ]; then
    say "plist:  $PLIST_DST"
    HOST=$(plist_env "$PLIST_DST" YGLASS_HOST)
    PORT=$(plist_env "$PLIST_DST" YGLASS_PORT)
    say "escucha en: ${HOST:-?}:${PORT:-?}"
else
    say "plist:  no instalado ($PLIST_DST no existe)"
fi
PORT=${PORT:-$(env_value YGLASS_PORT)}
PORT=${PORT:-8000}

if info=$(launchctl print "$SERVICE" 2>/dev/null); then
    # Campos de primer nivel de `launchctl print` (el formato no es estable, por eso solo se filtra).
    sed -n -E 's/^	(state|pid|runs|last exit code|last terminating signal) = /\1: /p' <<<"$info"
else
    say "launchd: no cargado"
fi

say ""
say "== Log $LOG_FILE (últimas $LINES líneas)"
if [ -f "$LOG_FILE" ]; then tail -n "$LINES" "$LOG_FILE"; else say "(no existe todavía)"; fi

say ""
say "== /health"
health_url "$PORT"
if out=$(health_once 2>&1); then
    say "OK $HEALTH_URL → $out"
    rc=0
else
    say "NO RESPONDE $HEALTH_URL ($out)"
    rc=1
fi

if [ "$FOLLOW" = 1 ] && [ -f "$LOG_FILE" ]; then
    say ""
    exec tail -n 0 -f "$LOG_FILE"
fi
exit $rc
