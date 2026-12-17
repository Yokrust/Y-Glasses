#!/usr/bin/env bash
# Junta en un informe markdown el diagnóstico y las mediciones de un día de pruebas en hardware.
#
# Uso:  tools/glass-report.sh [-s SERIAL] [-d DIR] [-l LOG_SERVIDOR] [-o INFORME.md] [--sin-doctor]
#
#   -d DIR         Carpeta de resultados (por defecto ~/Y-Glasses-mediciones/AAAA-MM-DD, la misma
#                  que usan glass-bench-latency.sh y glass-bench-battery.sh).
#   -s SERIAL      Dispositivo para el diagnóstico (si hay más de uno conectado).
#   -l ARCHIVO     Log del servidor: añade un resumen de TODAS las respuestas del día (por modelo,
#                  tiempos por etapa, fallos, fallback y conexiones).
#   -o ARCHIVO     Dónde escribir el informe (por defecto DIR/informe-AAAA-MM-DD-HHMM.md).
#   --sin-doctor   No ejecuta tools/glass-doctor.sh (p. ej. sin dispositivo conectado).
#   -h             Esta ayuda.
#
# Incluye, por este orden: resultados.md de DIR (la plantilla del plan rellenada a mano), el
# diagnóstico de glass-doctor.sh, los resúmenes latencia-*.md y bateria-*.md y el resumen del log.

# Las comillas invertidas de los printf son markdown, no sustituciones; el informe no se lee a sí
# mismo (find lo excluye).
# shellcheck disable=SC2016,SC2094
set -euo pipefail

DIR_TOOLS="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=glass-common.sh
source "$DIR_TOOLS/glass-common.sh"
# shellcheck source=glass-bench-common.sh
source "$DIR_TOOLS/glass-bench-common.sh"

uso() { awk 'NR==1 {next} /^#/ {sub(/^# ?/, ""); print; next} {exit}' "$0"; }

SERIAL_PEDIDO=""; DIR=""; LOG=""; INFORME=""; DOCTOR=1
while [[ $# -gt 0 ]]; do
    case "$1" in
        -s|-d|-l|-o) [[ $# -ge 2 ]] || muere "$1 necesita un valor" ;;
    esac
    case "$1" in
        -s) SERIAL_PEDIDO="$2"; shift 2 ;;
        -d) DIR="$2"; shift 2 ;;
        -l) LOG="$2"; shift 2 ;;
        -o) INFORME="$2"; shift 2 ;;
        --sin-doctor) DOCTOR=0; shift ;;
        -h|--help) uso; exit 0 ;;
        *) uso >&2; muere "opción desconocida: $1" ;;
    esac
done
DIR="${DIR:-$(dir_resultados_defecto)}"
[[ -d "$DIR" ]] || muere "no existe la carpeta de resultados '$DIR' (usa -d)."
[[ -z "$LOG" || -r "$LOG" ]] || muere "no puedo leer el log del servidor '$LOG'."
INFORME="${INFORME:-$DIR/informe-$(date +%Y-%m-%d-%H%M).md}"

# Baja un nivel los títulos de un markdown incluido ("# X" → "### X").
incluir() { sed -E 's/^(#+) /\1## /' "$1"; }

# Resumen de un log completo del servidor.
resumen_log() {
    local log="$1" filas
    filas="$(filtrar_respuestas <"$log")"
    local n
    n="$(grep -c . <<<"$filas" || true)"
    printf '## Log del servidor\n\n'
    printf -- '- Archivo: `%s` (%s líneas)\n' "$log" "$(wc -l <"$log" | tr -d ' ')"
    printf -- '- Respuestas: %s · conexiones: %s · desconexiones: %s\n' "$n" \
        "$(grep -c '\] conectado desde ' "$log" || true)" "$(grep -c '\] desconectado$' "$log" || true)"
    printf -- '- Fallos del pipeline: %s · fallback lanzado: %s · respondió el fallback: %s · dictados: %s\n' \
        "$(grep -c 'fallo en el pipeline' "$log" || true)" "$(grep -c 'Primario sin respuesta' "$log" || true)" \
        "$(grep -c 'Responde el fallback' "$log" || true)" "$(grep -c '\] dictado (' "$log" || true)"
    [[ "$n" -gt 0 ]] || { echo; return; }
    printf -- '- Por modelo: %s\n\n' "$(awk -F$'\037' '{print $7}' <<<"$filas" | sort | uniq -c |
        awk '{c=$1; $1=""; sub(/^ /, ""); printf "%s%s × %s", s, c, $0; s=", "}')"
    printf '| Etapa (ms) | n | mediana | p90 | máx | mín |\n|---|---:|---:|---:|---:|---:|\n'
    awk -F$'\037' '{print $3}' <<<"$filas" | fila_estadisticas "total_ms (todas)"
    awk -F$'\037' '$4 != "" {print $3}' <<<"$filas" | fila_estadisticas "total_ms (por voz)"
    awk -F$'\037' '$4 == "" {print $3}' <<<"$filas" | fila_estadisticas "total_ms (por texto, ask)"
    awk -F$'\037' '{print $4}' <<<"$filas" | fila_estadisticas "stt_ms"
    awk -F$'\037' '{print $5}' <<<"$filas" | fila_estadisticas "vlm_first_token_ms"
    awk -F$'\037' '{print $6}' <<<"$filas" | fila_estadisticas "vlm_ms"
    echo
    local lentas
    lentas="$(awk -F$'\037' '$3 > 2500 {printf "| %s | %s | %s | %s |\n", $1, $3, $7, $9}' <<<"$filas" | head -15)"
    if [[ -n "$lentas" ]]; then
        printf 'Respuestas de más de 2,5 s (máx. 15):\n\n| Hora | total_ms | Modelo | Texto |\n|---|---:|---|---|\n%s\n\n' "$lentas"
    fi
    local voz
    voz="$(awk -F$'\037' '$4 != "" {printf "| %s | %s | %s |\n", $1, $4, $9}' <<<"$filas" | tail -30)"
    if [[ -n "$voz" ]]; then
        printf 'Transcripciones (últimas 30; compáralas con lo que se dijo para estimar el WER):\n\n'
        printf '| Hora | stt_ms | Texto |\n|---|---:|---|\n%s\n\n' "$voz"
    fi
}

{
    printf '# Informe de pruebas en hardware · %s\n\n' "$(date '+%Y-%m-%d %H:%M')"
    printf 'Plan y umbrales: `docs/plan-pruebas-hardware.md`. Carpeta: `%s`.\n\n' "$DIR"

    if [[ -f "$DIR/resultados.md" ]]; then
        printf '## Resultados (plantilla rellenada)\n\n'
        incluir "$DIR/resultados.md"; echo
    else
        printf '_No hay `resultados.md` en la carpeta: copia ahí la plantilla del plan y rellénala._\n\n'
    fi

    if [[ "$DOCTOR" == 1 ]]; then
        printf '## Diagnóstico (glass-doctor.sh)\n\n```\n'
        args=(); [[ -n "$SERIAL_PEDIDO" ]] && args=(-s "$SERIAL_PEDIDO")
        NO_COLOR=1 "$DIR_TOOLS/glass-doctor.sh" ${args[@]+"${args[@]}"} 2>&1 || true
        printf '```\n\n'
    fi

    hay=0
    for f in "$DIR"/latencia-*.md; do
        [[ -f "$f" ]] || continue
        [[ $hay == 1 ]] || printf '## Latencia\n\n'
        hay=1; incluir "$f"; echo
    done
    hay=0
    for f in "$DIR"/bateria-*.md; do
        [[ -f "$f" ]] || continue
        [[ $hay == 1 ]] || printf '## Batería y temperatura\n\n'
        hay=1; incluir "$f"; echo
    done

    if [[ -n "$LOG" ]]; then resumen_log "$LOG"; fi

    printf '## Archivos\n\n'
    (cd "$DIR" && find . -maxdepth 1 -type f ! -name "$(basename "$INFORME")" | sed 's|^\./||' | sort | sed 's/^/- `/; s/$/`/')
} >"$INFORME"

ok "Informe: $INFORME"
