#!/usr/bin/env bash
# Mide la latencia de punta a punta de Y-Glasses en un teléfono o una Glass conectados por adb.
#
# Uso:  tools/glass-bench-latency.sh -l LOG_DEL_SERVIDOR [opciones]
#
# Lanza N preguntas con el extra `ask` (texto + la foto de ese momento) y, por cada una, lee del
# log del servidor los tiempos por etapa (stt_ms, vlm_first_token_ms, vlm_ms, total_ms). Calcula
# mediana, p90 y máximo, y guarda un CSV, un resumen en markdown y el logcat de la prueba.
#
#   -l ARCHIVO   Log del servidor (obligatorio). Arráncalo guardando la salida, por ejemplo:
#                  cd server && uv run yglass-server 2>&1 | tee ~/yglass-server.log
#   -s SERIAL    Dispositivo (si hay más de uno conectado).
#   -n N         Preguntas medidas (10).
#   -w N         Preguntas de calentamiento que no cuentan (1): la primera abre conexiones.
#   -p TEXTO     Pregunta ("¿Qué estoy viendo?").
#   -i SEG       Pausa entre preguntas (3).
#   -t SEG       Espera máxima por respuesta (30; 180 con --voz).
#   -u URL       server_url que se pone en la app antes de medir: reinicia la app (am start -S)
#                y espera a ver la conexión en el log del servidor.
#   -r URL       server_url que se deja al terminar, aunque falle o se interrumpa.
#   -o DIR       Carpeta de resultados (por defecto ~/Y-Glasses-mediciones/AAAA-MM-DD).
#   -e ETIQUETA  Se añade al nombre de los archivos (p. ej. wifi-casa, 5ghz, hotspot).
#   --voz        No envía preguntas: espera N respuestas a preguntas hechas por voz con el
#                touchpad (así se mide también stt_ms y el fin de voz real).
#   --hud        Además lee la latencia que pinta el HUD ("1,2 s"), medida por la app desde que
#                envía la pregunta hasta que llega la respuesta (uiautomator: ~2 s por pregunta).
#   -h           Esta ayuda.
#
# Columnas del CSV: ida_ms = hora del log del servidor al responder − hora a la que este script
# lanzó `am start` (solo vale si el servidor corre en este ordenador); deteccion_ms = cuándo vio
# el script la respuesta en el log (resolución ~0,1 s); el resto son los `timings` del servidor.
set -euo pipefail

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=glass-common.sh
source "$DIR/glass-common.sh"
# shellcheck source=glass-bench-common.sh
source "$DIR/glass-bench-common.sh"

uso() { awk 'NR==1 {next} /^#/ {sub(/^# ?/, ""); print; next} {exit}' "$0"; }

LOG=""; SERIAL_PEDIDO=""; N=10; CALENTAR=1; PREGUNTA="¿Qué estoy viendo?"; PAUSA=3; TIMEOUT=""
URL=""; URL_FINAL=""; SALIDA=""; ETIQUETA=""; VOZ=0; HUD=0
while [[ $# -gt 0 ]]; do
    case "$1" in
        -l|-s|-n|-w|-p|-i|-t|-u|-r|-o|-e) [[ $# -ge 2 ]] || muere "$1 necesita un valor" ;;
    esac
    case "$1" in
        -l) LOG="$2"; shift 2 ;;
        -s) SERIAL_PEDIDO="$2"; shift 2 ;;
        -n) N="$2"; shift 2 ;;
        -w) CALENTAR="$2"; shift 2 ;;
        -p) PREGUNTA="$2"; shift 2 ;;
        -i) PAUSA="$2"; shift 2 ;;
        -t) TIMEOUT="$2"; shift 2 ;;
        -u) URL="$2"; shift 2 ;;
        -r) URL_FINAL="$2"; shift 2 ;;
        -o) SALIDA="$2"; shift 2 ;;
        -e) ETIQUETA="$2"; shift 2 ;;
        --voz) VOZ=1; shift ;;
        --hud) HUD=1; shift ;;
        -h|--help) uso; exit 0 ;;
        *) uso >&2; muere "opción desconocida: $1" ;;
    esac
done
[[ -n "$LOG" ]] || { uso >&2; muere "falta -l con el log del servidor."; }
[[ -f "$LOG" && -r "$LOG" ]] || muere "no puedo leer el log del servidor '$LOG'."
for v in N CALENTAR; do [[ "${!v}" =~ ^[0-9]+$ ]] || muere "$v debe ser un número entero."; done
[[ "$N" -ge 1 ]] || muere "-n debe ser al menos 1."
[[ "$PAUSA" =~ ^[0-9]+(\.[0-9]+)?$ ]] || muere "-i debe ser un número de segundos."
if [[ -z "$TIMEOUT" ]]; then if [[ "$VOZ" == 1 ]]; then TIMEOUT=180; else TIMEOUT=30; fi; fi
[[ "$TIMEOUT" =~ ^[0-9]+$ ]] || muere "-t debe ser un número entero de segundos."
if [[ "$VOZ" == 1 ]]; then CALENTAR=0; fi

buscar_adb
elegir_dispositivo "$SERIAL_PEDIDO"
[[ "$ADB_ESTADO" == "device" ]] || muere "el dispositivo $SERIAL está '$ADB_ESTADO'. Ejecuta tools/glass-doctor.sh."
exigir_app

SALIDA="${SALIDA:-$(dir_resultados_defecto)}"
mkdir -p "$SALIDA"
modelo="$(prop ro.product.model)"
marca="$(date +%H%M%S)"
base="$SALIDA/latencia-$(tr -c 'A-Za-z0-9_-' '_' <<<"$modelo" | sed 's/_*$//')${ETIQUETA:+-$ETIQUETA}-$marca"
CSV="$base.csv"; RESUMEN="$base.md"; LOGCAT="$base.logcat.txt"

# ---- limpieza: logcat en segundo plano y URL final ---------------------------------------------
PID_LOGCAT=""
UI_REMOTO="/sdcard/yg-bench-ui.xml"
limpiar() {
    local rc=$?
    [[ -n "$PID_LOGCAT" ]] && kill "$PID_LOGCAT" 2>/dev/null || true
    [[ "$HUD" == 1 ]] && sh_glass rm -f "$UI_REMOTO" >/dev/null
    if [[ -n "$URL_FINAL" ]]; then
        if "${ADB[@]}" shell "am start -n $ACTIVIDAD --es server_url $(comillas_shell "$URL_FINAL")" >/dev/null 2>&1; then
            info "server_url restaurada: $URL_FINAL"
        else
            aviso "no pude restaurar server_url a $URL_FINAL: hazlo a mano con el extra server_url."
        fi
    fi
    exit "$rc"
}
trap limpiar EXIT
trap 'exit 130' INT TERM

titulo "Latencia · $modelo ($SERIAL)"
info "Log del servidor: $LOG"
if es_emulador; then nota "Es un EMULADOR: sirve para probar el script, no para medir la Glass."; fi

# ---- 1. conectar -------------------------------------------------------------------------------
# Espera hasta $2 s a que aparezca en el log, desde el byte $1, una línea que case con $3.
esperar_en_log() {
    local desde="$1" limite=$(( $(date +%s) + $2 )) patron="$3"
    while [[ $(date +%s) -le $limite ]]; do
        if grep -qE "$patron" <<<"$(desde_byte "$LOG" "$desde")"; then return 0; fi
        sleep 0.2
    done
    return 1
}

if [[ -n "$URL" ]]; then
    off="$(tamano "$LOG")"
    info "Reiniciando la app con server_url=${URL}…"
    # -S para la app antes: así siempre abre una conexión nueva y se puede comprobar en el log.
    "${ADB[@]}" shell "am start -S -n $ACTIVIDAD --es server_url $(comillas_shell "$URL")" >/dev/null 2>&1
    if esperar_en_log "$off" 20 '\] conectado desde '; then
        ok "La app se ha conectado al servidor."
    else
        fallo "La app no se ha conectado en 20 s a $URL."
        info "Comprueba que el servidor escucha en la red (YGLASS_HOST=0.0.0.0), la IP y el token,"
        info "y que el móvil/la Glass está en la misma Wi-Fi. El HUD muestra 'reconectando en N s'."
        exit 1
    fi
else
    "${ADB[@]}" shell "am start -n $ACTIVIDAD" >/dev/null 2>&1 || true
    nota "Sin -u: se usa la server_url que ya tenga la app (si no está conectada, la pregunta espera)."
fi

"${ADB[@]}" logcat -v time -T 1 '*:I' 'YG.CameraFrameSource:D' 'HudViewModel:D' >"$LOGCAT" 2>/dev/null &
PID_LOGCAT=$!

# ---- 2. preguntas ------------------------------------------------------------------------------
# Latencia que pinta el HUD (HudText.latency: "820 ms" o "1,4 s") → ms, o vacío.
latencia_hud() {
    local xml texto
    "${ADB[@]}" shell uiautomator dump "$UI_REMOTO" >/dev/null 2>&1 || return 0
    xml="$("${ADB[@]}" exec-out cat "$UI_REMOTO" 2>/dev/null || true)"
    texto="$(grep -oE 'text="[^"]*([0-9]+ ms|[0-9]+,[0-9] s)[^"]*"' <<<"$xml" | head -1 || true)"
    if [[ "$texto" =~ ([0-9]+)\ ms ]]; then printf '%s' "${BASH_REMATCH[1]}"
    elif [[ "$texto" =~ ([0-9]+),([0-9])\ s ]]; then printf '%s' "$(( BASH_REMATCH[1] * 1000 + BASH_REMATCH[2] * 100 ))"
    fi
}

echo "n,fase,inicio,estado,ida_ms,deteccion_ms,total_ms,stt_ms,vlm_first_token_ms,vlm_ms,hud_ms,modelo,memoria,sesion,texto" >"$CSV"
TOTAL=$((CALENTAR + N))
if [[ "$VOZ" == 1 ]]; then
    titulo "Esperando $N preguntas por voz"
    info "Haz las preguntas con el touchpad (tap, habla y calla). Ctrl+C para terminar antes."
else
    titulo "Lanzando $TOTAL preguntas ($CALENTAR de calentamiento): \"$PREGUNTA\""
fi
AVISO_RELOJ=0
for ((i = 1; i <= TOTAL; i++)); do
    fase="medida"; [[ $i -le $CALENTAR ]] && fase="calentamiento"
    off="$(tamano "$LOG")"
    inicio="$(date '+%Y-%m-%dT%H:%M:%S')"
    t0="$(ahora_ms)"
    if [[ "$VOZ" == 0 ]]; then
        "${ADB[@]}" shell "am start -n $ACTIVIDAD --es ask $(comillas_shell "$PREGUNTA")" >/dev/null 2>&1 ||
            aviso "am start falló en la pregunta $i"
    fi
    fila=""; estado="timeout"; limite=$(( $(date +%s) + TIMEOUT ))
    while [[ $(date +%s) -le $limite ]]; do
        nuevo="$(desde_byte "$LOG" "$off")"
        fila="$(filtrar_respuestas <<<"$nuevo" | head -1)"
        if [[ -n "$fila" ]]; then estado="ok"; break; fi
        if grep -q 'fallo en el pipeline' <<<"$nuevo"; then estado="error"; break; fi
        sleep 0.1
    done
    t1="$(ahora_ms)"
    deteccion=$((t1 - t0)); ida=""; hud=""
    hora=""; sesion=""; total=""; stt=""; primero=""; vlm=""; modelo_r=""; memoria=""; texto=""
    if [[ -n "$fila" ]]; then
        IFS=$'\037' read -r hora sesion total stt primero vlm modelo_r memoria texto <<<"$fila"
        if [[ "$VOZ" == 0 ]]; then
            t_srv="$(asctime_a_ms "$hora" || true)"
            if [[ -n "$t_srv" ]]; then
                ida=$((t_srv - t0))
                # Reloj del servidor distinto del de este ordenador (servidor remoto): no vale.
                if [[ $ida -lt 0 || $ida -gt $((deteccion + 1500)) ]]; then ida=""; AVISO_RELOJ=1; fi
            fi
        else
            deteccion=""
        fi
        if [[ "$HUD" == 1 ]]; then sleep 0.3; hud="$(latencia_hud)"; fi
    fi
    {
        printf '%s,%s,%s,%s,%s,%s,' "$i" "$fase" "$inicio" "$estado" "$ida" "$deteccion"
        printf '%s,%s,%s,%s,%s,' "$total" "$stt" "$primero" "$vlm" "$hud"
        printf '%s,%s,%s,%s\n' "$(csv "$modelo_r")" "$memoria" "$sesion" "$(csv "$texto")"
    } >>"$CSV"
    etiqueta_fase=""; [[ "$fase" == "calentamiento" ]] && etiqueta_fase=" (calentamiento)"
    case "$estado" in
        ok)
            linea="total ${total} ms"
            [[ -n "$stt" ]] && linea+=" · stt ${stt}"
            [[ -n "$primero" ]] && linea+=" · 1er token ${primero}"
            [[ -n "$ida" ]] && linea+=" · ida ${ida} ms"
            [[ -n "$hud" ]] && linea+=" · HUD ${hud} ms"
            ok "$i/$TOTAL$etiqueta_fase  $linea · $modelo_r${texto:+ · \"$texto\"}" ;;
        error) fallo "$i/$TOTAL$etiqueta_fase  el servidor registró un fallo en el pipeline (mira su log)" ;;
        *) fallo "$i/$TOTAL$etiqueta_fase  sin respuesta en ${TIMEOUT} s" ;;
    esac
    if [[ $i -lt $TOTAL && "$VOZ" == 0 ]]; then sleep "$PAUSA"; fi
done
sleep 0.5
kill "$PID_LOGCAT" 2>/dev/null || true; PID_LOGCAT=""

# ---- 3. resumen --------------------------------------------------------------------------------
# Columna $1 (por nombre) de las filas medidas con estado ok.
columna() {
    awk -F, -v c="$1" 'NR==1 { for (k = 1; k <= NF; k++) if ($k == c) col = k; next }
                       $2 == "medida" && $4 == "ok" { print $col }' "$CSV"
}
n_ok="$(awk -F, 'NR>1 && $2=="medida" && $4=="ok"' "$CSV" | wc -l | tr -d ' ')"
n_mal="$(awk -F, 'NR>1 && $2=="medida" && $4!="ok"' "$CSV" | wc -l | tr -d ' ')"
modelos="$(awk -F, 'NR>1 && $2=="medida" && $4=="ok" {print $12}' "$CSV" | sort | uniq -c | awk '{printf "%s%s×%s", s, $1, $2; s=", "}')"
capturas="$(grep -oE 'capture\(\): [0-9]+ B, conversión [0-9]+ ms \+ JPEG [0-9]+ ms' "$LOGCAT" || true)"
reconexiones="$(grep -c 'Conexión perdida' "$LOGCAT" || true)"

# Métrica principal para el veredicto: lo más cercano a "lo que espera el usuario".
if [[ "$HUD" == 1 && -n "$(columna hud_ms | grep -E '[0-9]' || true)" ]]; then principal="hud_ms"
elif [[ "$VOZ" == 0 && -n "$(columna ida_ms | grep -E '[0-9]' || true)" ]]; then principal="ida_ms"
else principal="total_ms"; fi
UMBRAL_MEDIANA="${YG_UMBRAL_MEDIANA_MS:-1500}"
UMBRAL_P90="${YG_UMBRAL_P90_MS:-2500}"

# shellcheck disable=SC2016  # las comillas invertidas son markdown, no sustituciones
{
    printf '# Latencia · %s (%s)\n\n' "$modelo" "$SERIAL"
    printf -- '- Fecha: %s\n' "$(date '+%Y-%m-%d %H:%M')"
    printf -- '- Dispositivo: %s %s · Android %s · build %s\n' "$(prop ro.product.manufacturer)" "$modelo" \
        "$(prop ro.build.version.release)" "$(prop ro.build.id)"
    if [[ "$VOZ" == 1 ]]; then printf -- '- Modo: preguntas por voz (touchpad)\n'
    else printf -- '- Modo: extra `ask` · pregunta: "%s" · pausa %s s\n' "$PREGUNTA" "$PAUSA"; fi
    printf -- '- Preguntas medidas: %s correctas, %s fallidas o sin respuesta (más %s de calentamiento)\n' \
        "$n_ok" "$n_mal" "$CALENTAR"
    printf -- '- Modelos que respondieron: %s\n' "${modelos:-—}"
    printf -- '- Reconexiones del WebSocket durante la prueba: %s\n' "$reconexiones"
    printf -- '- Archivos: `%s`, `%s`\n\n' "$(basename "$CSV")" "$(basename "$LOGCAT")"
    printf '| Medida (ms) | n | mediana | p90 | máx | mín |\n|---|---:|---:|---:|---:|---:|\n'
    columna ida_ms | fila_estadisticas "ida (am start → respuesta en el servidor)"
    columna deteccion_ms | fila_estadisticas "detección en el log (± 100 ms)"
    columna hud_ms | fila_estadisticas "HUD (medida por la app)"
    columna total_ms | fila_estadisticas "servidor: total_ms"
    columna stt_ms | fila_estadisticas "servidor: stt_ms"
    columna vlm_first_token_ms | fila_estadisticas "servidor: vlm_first_token_ms"
    columna vlm_ms | fila_estadisticas "servidor: vlm_ms"
    if [[ -n "$capturas" ]]; then
        awk '{print $5 + $9}' <<<"$capturas" | fila_estadisticas "app: capture() YUV→JPEG (todas, con calentamiento)"
        awk '{print $2}' <<<"$capturas" | fila_estadisticas "app: tamaño del JPEG (bytes)"
    fi
    echo
    st="$(columna "$principal" | estadisticas)"
    if [[ "$st" != "0" ]]; then
        # shellcheck disable=SC2086
        set -- $st
        veredicto="✘ NO CUMPLE"
        [[ "$2" -le "$UMBRAL_MEDIANA" && "$3" -le "$UMBRAL_P90" ]] && veredicto="✔ CUMPLE"
        printf '**%s** con `%s`: mediana %s ms (umbral ≤ %s) y p90 %s ms (umbral ≤ %s).\n' \
            "$veredicto" "$principal" "$2" "$UMBRAL_MEDIANA" "$3" "$UMBRAL_P90"
    else
        printf '**Sin datos**: ninguna pregunta medida tuvo respuesta.\n'
    fi
    if [[ "$principal" == "total_ms" ]]; then
        printf '\n_Ojo: `total_ms` es solo el tiempo dentro del servidor; no incluye la red, la foto ni el fin de voz._\n'
    fi
    if [[ "$AVISO_RELOJ" == 1 ]]; then
        printf '\n_`ida_ms` se ha descartado en alguna pregunta: el reloj del servidor no coincide con el de este ordenador._\n'
    fi
} >"$RESUMEN"

titulo "Resumen"
sed -e '1,2d' "$RESUMEN" | sed 's/^/  /'
echo
ok "CSV:     $CSV"
ok "Resumen: $RESUMEN"
ok "Logcat:  $LOGCAT"
[[ "$n_ok" -gt 0 ]] || exit 1
