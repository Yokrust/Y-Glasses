#!/bin/bash
# Desinstala el LaunchAgent del servidor Y-Glasses: lo para y borra el plist de
# ~/Library/LaunchAgents. No toca server/.env, server/data/ ni el entorno de uv.
#
#   deploy/macos/uninstall.sh [--purge-logs] [--dry-run]
#
#   --purge-logs   Borra también ~/Library/Logs/yglasses/.
#   --dry-run      Muestra lo que haría sin cambiar nada.
set -euo pipefail

# shellcheck source=common.sh
. "$(dirname "${BASH_SOURCE[0]}")/common.sh"

PURGE=0
while [ $# -gt 0 ]; do
    case $1 in
        --purge-logs) PURGE=1 ;;
        --dry-run) DRY_RUN=1 ;;
        -h | --help) awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "$0"; exit 0 ;;
        *) die "opción desconocida: $1 (ver --help)" ;;
    esac
    shift
done

if service_loaded; then
    run launchctl bootout "$SERVICE" || true
    if [ "$DRY_RUN" = 0 ]; then
        for _ in $(seq 1 20); do service_loaded || break; sleep 0.5; done
        service_loaded && warn "el servicio sigue cargado; prueba: launchctl bootout $SERVICE"
    fi
else
    say "El servicio $SERVICE no está cargado."
fi

if [ -f "$PLIST_DST" ]; then
    run rm -f "$PLIST_DST"
else
    say "No hay plist en $PLIST_DST."
fi

if [ "$PURGE" = 1 ] && [ -d "$LOG_DIR" ]; then
    run rm -rf "$LOG_DIR"
elif [ -d "$LOG_DIR" ]; then
    say "Logs conservados en $LOG_DIR (bórralos con --purge-logs)."
fi

if [ "$DRY_RUN" = 1 ]; then say "(--dry-run: no se ha cambiado nada)"; else say "Desinstalado."; fi
