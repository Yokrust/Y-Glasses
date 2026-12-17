#!/usr/bin/env bash
# Mide batería y temperatura de un teléfono o una Glass mientras Y-Glasses trabaja.
#
# Uso:  tools/glass-bench-battery.sh [opciones]
#       tools/glass-bench-battery.sh --recoger [-s SERIAL]
#
# Copia un muestreador al dispositivo (/data/local/tmp) que, cada INTERVALO, apunta en un CSV
# `dumpsys battery` (nivel, temperatura, voltaje, estado), la corriente si se puede leer, la zona
# térmica más caliente, `dumpsys thermalservice` si existe, la CPU usada por la app, si la
# pantalla está encendida y si la app está en primer plano. El muestreo corre DENTRO del
# dispositivo: sigue aunque se corte adb. Al terminar trae el CSV y calcula el consumo en %/h
# (regresión lineal del nivel), la autonomía estimada y las temperaturas máximas.
#
#   -s SERIAL        Dispositivo (si hay más de uno conectado).
#   -m MIN           Duración en minutos (30).
#   -i SEG           Intervalo de muestreo en segundos (60).
#   --perfil P       Qué hace la app durante la prueba (por defecto, tipico):
#                      reposo     app en primer plano sin preguntas (cámara abierta, pantalla on)
#                      tipico     una pregunta con `ask` cada --ask-cada s (90)
#                      streaming  teleprompter abierto: micro y WebSocket transmitiendo sin parar
#                      escaneo    modo escaneo relanzado cada 25 s (cámara + decodificación)
#                      nada       no toca la app (para medir otra cosa, o la línea base sin app)
#   --ask-cada SEG   Cada cuánto se pregunta en el perfil tipico (90).
#   -p TEXTO         Pregunta del perfil tipico ("¿Qué estoy viendo?").
#   --teleprompter ID  Guion del perfil streaming (cambio-filtro-hidraulico).
#   --capacidad MAH  Capacidad de la batería para estimar mA (800 en la Glass EE2; si no, nada).
#   --umbral PCT_H   Consumo máximo aceptable en %/h (por perfil: reposo 35, tipico 45,
#                    streaming 60, escaneo 70; ver docs/plan-pruebas-hardware.md).
#   --umbral-temp C  Temperatura máxima aceptable de la batería en °C (42).
#   --desconectar    Arranca el muestreo y termina en seguida: desconecta el cable (o adb por
#                    Wi-Fi) y, al acabar, recoge los datos con --recoger.
#   --recoger        Para el muestreo si sigue, trae el CSV y hace el resumen.
#   --permitir-carga No avisa si el dispositivo se está cargando (la medida de consumo no vale).
#   -o DIR           Carpeta de resultados (por defecto ~/Y-Glasses-mediciones/AAAA-MM-DD).
#   -e ETIQUETA      Se añade al nombre de los archivos.
#   -h               Esta ayuda.
#
# IMPORTANTE: con el cable USB conectado el dispositivo se carga y el consumo sale falseado.
# Usa adb por Wi-Fi (adb tcpip 5555 && adb connect IP:5555) o --desconectar.
set -euo pipefail

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=glass-common.sh
source "$DIR/glass-common.sh"
# shellcheck source=glass-bench-common.sh
source "$DIR/glass-bench-common.sh"

uso() { awk 'NR==1 {next} /^#/ {sub(/^# ?/, ""); print; next} {exit}' "$0"; }

SERIAL_PEDIDO=""; MIN=30; INTERVALO=60; PERFIL="tipico"; ASK_CADA=90; PREGUNTA="¿Qué estoy viendo?"
GUION="cambio-filtro-hidraulico"; CAPACIDAD=""; UMBRAL=""; UMBRAL_TEMP=42; DESCONECTAR=0; RECOGER=0
PERMITIR_CARGA=0; SALIDA=""; ETIQUETA=""
while [[ $# -gt 0 ]]; do
    case "$1" in
        -s|-m|-i|-p|-o|-e|--perfil|--ask-cada|--teleprompter|--capacidad|--umbral|--umbral-temp)
            [[ $# -ge 2 ]] || muere "$1 necesita un valor" ;;
    esac
    case "$1" in
        -s) SERIAL_PEDIDO="$2"; shift 2 ;;
        -m) MIN="$2"; shift 2 ;;
        -i) INTERVALO="$2"; shift 2 ;;
        -p) PREGUNTA="$2"; shift 2 ;;
        -o) SALIDA="$2"; shift 2 ;;
        -e) ETIQUETA="$2"; shift 2 ;;
        --perfil) PERFIL="$2"; shift 2 ;;
        --ask-cada) ASK_CADA="$2"; shift 2 ;;
        --teleprompter) GUION="$2"; shift 2 ;;
        --capacidad) CAPACIDAD="$2"; shift 2 ;;
        --umbral) UMBRAL="$2"; shift 2 ;;
        --umbral-temp) UMBRAL_TEMP="$2"; shift 2 ;;
        --desconectar) DESCONECTAR=1; shift ;;
        --recoger) RECOGER=1; shift ;;
        --permitir-carga) PERMITIR_CARGA=1; shift ;;
        -h|--help) uso; exit 0 ;;
        *) uso >&2; muere "opción desconocida: $1" ;;
    esac
done
for v in MIN INTERVALO ASK_CADA UMBRAL_TEMP; do [[ "${!v}" =~ ^[0-9]+$ ]] || muere "$v debe ser un número entero."; done
[[ -z "$CAPACIDAD" || "$CAPACIDAD" =~ ^[0-9]+$ ]] || muere "--capacidad debe ser un número entero (mAh)."
[[ -z "$UMBRAL" || "$UMBRAL" =~ ^[0-9]+(\.[0-9]+)?$ ]] || muere "--umbral debe ser un número (%/h)."
[[ "$MIN" -ge 1 && "$INTERVALO" -ge 5 ]] || muere "la duración mínima es 1 min y el intervalo mínimo, 5 s."
# Umbral de consumo por perfil (%/h), salvo que se haya dado --umbral.
UMBRAL_USUARIO="$UMBRAL"
fijar_umbral() {
    case "$PERFIL" in
        reposo) UMBRAL="${UMBRAL_USUARIO:-35}" ;;
        tipico) UMBRAL="${UMBRAL_USUARIO:-45}" ;;
        streaming) UMBRAL="${UMBRAL_USUARIO:-60}" ;;
        escaneo) UMBRAL="${UMBRAL_USUARIO:-70}" ;;
        nada) UMBRAL="$UMBRAL_USUARIO" ;;
        *) muere "perfil desconocido: $PERFIL (reposo, tipico, streaming, escaneo o nada)" ;;
    esac
}
fijar_umbral

buscar_adb
elegir_dispositivo "$SERIAL_PEDIDO"
[[ "$ADB_ESTADO" == "device" ]] || muere "el dispositivo $SERIAL está '$ADB_ESTADO'. Ejecuta tools/glass-doctor.sh."

REMOTO_DIR="/data/local/tmp"
REMOTO_SH="$REMOTO_DIR/yg-bateria.sh"
REMOTO_CSV="$REMOTO_DIR/yg-bateria.csv"
REMOTO_INFO="$REMOTO_DIR/yg-bateria.info"
REMOTO_PARAR="$REMOTO_DIR/yg-bateria.parar"
CABECERA="epoch,nivel_pct,temp_bateria_dc,voltaje_mv,estado,ac,usb,corriente_now,zona_max_c,zona_max,termico,pid_app,cpu_ticks_app,pantalla,app_en_frente"

SALIDA="${SALIDA:-$(dir_resultados_defecto)}"
mkdir -p "$SALIDA"
modelo="$(prop ro.product.model)"
if [[ -z "$CAPACIDAD" && "$modelo" == *Glass* ]]; then CAPACIDAD=800; fi

# ---- muestreador (sh de Android: mksh/toybox) --------------------------------------------------
generar_muestreador() {
    printf '#!/system/bin/sh\n# Generado por glass-bench-battery.sh (Y-Glasses). Se puede borrar.\n'
    printf 'CSV=%s\nPARAR=%s\nPAQ=%s\nACT=%s\n' "$REMOTO_CSV" "$REMOTO_PARAR" "$PAQUETE" "$ACTIVIDAD"
    printf 'INTERVALO=%s\nDURACION=%s\nPERFIL=%s\nASK_CADA=%s\nPREGUNTA=%s\nGUION=%s\nCABECERA=%s\n' \
        "$INTERVALO" "$((MIN * 60))" "$PERFIL" "$ASK_CADA" "$(comillas_shell "$PREGUNTA")" \
        "$(comillas_shell "$GUION")" "$CABECERA"
    cat <<'EOF'
muestra() {
    b=$(dumpsys battery 2>/dev/null)
    v() { echo "$b" | grep -m1 "^ *$1:" | sed 's/^[^:]*: *//' | tr -d '\r'; }
    cur=""
    for f in /sys/class/power_supply/battery/current_now /sys/class/power_supply/bms/current_now; do
        if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); break; fi
    done
    zmax=""; zn=""
    for z in /sys/class/thermal/thermal_zone*; do
        [ -r "$z/temp" ] || continue
        t=$(cat "$z/temp" 2>/dev/null)
        case "$t" in ''|*[!0-9-]*) continue ;; esac
        [ "$t" -gt 1000 ] && t=$((t / 1000))
        [ "$t" -gt 150 ] && continue
        if [ -z "$zmax" ] || [ "$t" -gt "$zmax" ]; then zmax=$t; zn=$(cat "$z/type" 2>/dev/null | tr -d ' ,'); fi
    done
    term=$(dumpsys thermalservice 2>/dev/null | grep -m1 -i 'thermal status' | sed 's/^[^:]*: *//' | tr -d '\r ,')
    pid=$(pidof "$PAQ" 2>/dev/null | cut -d' ' -f1)
    ticks=""
    if [ -n "$pid" ] && [ -r "/proc/$pid/stat" ]; then
        set -- $(cat "/proc/$pid/stat")
        ticks=$((${14} + ${15}))
    fi
    pant=$(dumpsys power 2>/dev/null | grep -m1 'mWakefulness=' | sed 's/.*=//' | tr -d '\r ')
    frente=0
    dumpsys window windows 2>/dev/null | grep -m1 'mCurrentFocus' | grep -q "$PAQ" && frente=1
    echo "$(date +%s),$(v level),$(v temperature),$(v voltage),$(v status),$(v 'AC powered'),$(v 'USB powered'),$cur,$zmax,$zn,$term,$pid,$ticks,$pant,$frente"
}

accion() {
    case "$PERFIL" in
        tipico) am start -n "$ACT" --es ask "$PREGUNTA" >/dev/null 2>&1 ;;
        escaneo) am start -n "$ACT" --ez scan true >/dev/null 2>&1 ;;
    esac
}

rm -f "$PARAR"
echo "$CABECERA" > "$CSV"
case "$PERFIL" in
    reposo|tipico|escaneo) am start -n "$ACT" >/dev/null 2>&1 ;;
    streaming) am start -n "$ACT" --es teleprompter "$GUION" >/dev/null 2>&1 ;;
esac
case "$PERFIL" in
    tipico) CADA=$ASK_CADA ;;
    escaneo) CADA=25 ;;
    *) CADA=0 ;;
esac
inicio=$(date +%s); fin=$((inicio + DURACION)); prox_m=$inicio; prox_a=$((inicio + 5))
while :; do
    ahora=$(date +%s)
    [ -f "$PARAR" ] && break
    if [ "$ahora" -ge "$prox_m" ]; then
        muestra >> "$CSV"
        prox_m=$((prox_m + INTERVALO))
        [ "$ahora" -ge "$fin" ] && break
    fi
    if [ "$CADA" -gt 0 ] && [ "$ahora" -ge "$prox_a" ] && [ "$ahora" -lt "$fin" ]; then
        accion
        prox_a=$((ahora + CADA))
    fi
    sleep 1
done
echo fin >> "$PARAR.hecho"
EOF
}

# ---- resumen -----------------------------------------------------------------------------------
resumir() {
    local csv="$1" resumen="$2" info="${3:-}"
    local n
    n="$(($(wc -l <"$csv") - 1))"
    [[ "$n" -ge 1 ]] || muere "el CSV $csv no tiene muestras."
    # Una pasada de awk: duración, regresión del nivel, temperaturas, CPU de la app, carga.
    local calc
    calc="$(awk -F, -v cap="${CAPACIDAD:-0}" '
        NR == 1 { next }
        $2 == "" { next }
        {
            k++; t = $1; if (k == 1) { t0 = t; l0 = $2; tb0 = $3 }
            x = (t - t0) / 3600; y = $2
            sx += x; sy += y; sxx += x * x; sxy += x * y
            l1 = $2; t1 = t; tb1 = $3
            if ($3 != "" && (tbmax == "" || $3 > tbmax)) tbmax = $3
            if ($9 != "" && (zmax == "" || $9 + 0 > zmax + 0)) { zmax = $9; zn = $10 }
            if ($11 != "") term[$11]++
            if ($5 == 2 || $6 == "true" || $7 == "true") carga++
            if ($14 != "" && $14 != "Awake") dormida++
            if ($15 == "1") frente++
            if ($12 != "" && $12 == ppid && $13 != "" && pt != "") { dt += t - pt0; dticks += $13 - pt }
            ppid = $12; pt = $13; pt0 = t
        }
        END {
            h = (t1 - t0) / 3600
            den = k * sxx - sx * sx
            pend = (den > 0) ? (k * sxy - sx * sy) / den : 0
            consumo = -pend; if (consumo > -0.05 && consumo < 0.05) consumo = 0
            simple = (h > 0) ? (l0 - l1) / h : 0
            cpu = (dt > 0) ? dticks / dt : -1          # ticks/s con CLK_TCK=100 → % de un núcleo
            tlist = ""; for (s in term) tlist = tlist s "×" term[s] " "
            printf "k=%d h=%.3f l0=%s l1=%s consumo=%.1f simple=%.1f tb0=%s tb1=%s tbmax=%s zmax=%s zn=%s carga=%d dormida=%d frente=%d cpu=%.1f term=%s\n", \
                k, h, l0, l1, consumo, simple, tb0, tb1, tbmax, zmax, zn, carga, dormida, frente, cpu, tlist
        }' "$csv")"
    local k h l0 l1 consumo simple tb0 tb1 tbmax zmax zn carga dormida frente cpu term
    k="$(sed -E 's/.*k=([^ ]*).*/\1/' <<<"$calc")";        h="$(sed -E 's/.* h=([^ ]*).*/\1/' <<<"$calc")"
    l0="$(sed -E 's/.* l0=([^ ]*).*/\1/' <<<"$calc")";     l1="$(sed -E 's/.* l1=([^ ]*).*/\1/' <<<"$calc")"
    consumo="$(sed -E 's/.* consumo=([^ ]*).*/\1/' <<<"$calc")"; simple="$(sed -E 's/.* simple=([^ ]*).*/\1/' <<<"$calc")"
    tb0="$(sed -E 's/.* tb0=([^ ]*).*/\1/' <<<"$calc")";   tb1="$(sed -E 's/.* tb1=([^ ]*).*/\1/' <<<"$calc")"
    tbmax="$(sed -E 's/.* tbmax=([^ ]*).*/\1/' <<<"$calc")"
    zmax="$(sed -E 's/.* zmax=([^ ]*).*/\1/' <<<"$calc")"; zn="$(sed -E 's/.* zn=([^ ]*).*/\1/' <<<"$calc")"
    carga="$(sed -E 's/.* carga=([^ ]*).*/\1/' <<<"$calc")"; dormida="$(sed -E 's/.* dormida=([^ ]*).*/\1/' <<<"$calc")"
    frente="$(sed -E 's/.* frente=([^ ]*).*/\1/' <<<"$calc")"; cpu="$(sed -E 's/.* cpu=([^ ]*).*/\1/' <<<"$calc")"
    term="$(sed -E 's/.* term=(.*)$/\1/' <<<"$calc")"
    grados() { [[ "$1" =~ ^-?[0-9]+$ ]] && awk -v t="$1" 'BEGIN { printf "%.1f", t / 10 }' || printf '—'; }

    local veredicto_c="" veredicto_t="" autonomia="—" ma="—"
    if awk -v c="$consumo" 'BEGIN { exit !(c > 0.1) }'; then
        autonomia="$(awk -v c="$consumo" 'BEGIN { printf "%.1f h", 100 / c }')"
        if [[ -n "$CAPACIDAD" ]]; then ma="$(awk -v c="$consumo" -v cap="$CAPACIDAD" 'BEGIN { printf "%.0f mA", c * cap / 100 }')"; fi
    fi
    if [[ -n "$UMBRAL" && "$l0" == "$l1" ]]; then
        veredicto_c="— SIN DATOS"
    elif [[ -n "$UMBRAL" ]]; then
        if awk -v c="$consumo" -v u="$UMBRAL" 'BEGIN { exit !(c <= u) }'; then veredicto_c="✔ CUMPLE"; else veredicto_c="✘ NO CUMPLE"; fi
    fi
    if [[ "$tbmax" =~ ^[0-9]+$ ]]; then
        if [[ "$tbmax" -le $((UMBRAL_TEMP * 10)) ]]; then veredicto_t="✔ CUMPLE"; else veredicto_t="✘ NO CUMPLE"; fi
    fi

    # shellcheck disable=SC2016  # las comillas invertidas son markdown
    {
        printf '# Batería · %s (%s) · perfil %s\n\n' "$modelo" "$SERIAL" "$PERFIL"
        [[ -n "$info" ]] && printf -- '- %s\n' "$info"
        printf -- '- Muestras: %s en %s h (cada %s s de media) · archivo `%s`\n' "$k" "$h" \
            "$(awk -v h="$h" -v k="$k" 'BEGIN { if (k > 1) printf "%.0f", h * 3600 / (k - 1); else printf "—" }')" "$(basename "$csv")"
        printf -- '- Nivel: %s %% → %s %%\n' "$l0" "$l1"
        printf -- '- **Consumo: %s %%/h** (regresión lineal; inicio-fin: %s %%/h) · autonomía estimada %s · ~%s\n' \
            "$consumo" "$simple" "$autonomia" "$ma"
        printf -- '- Temperatura de la batería: %s °C → %s °C (máx. %s °C)\n' "$(grados "$tb0")" "$(grados "$tb1")" "$(grados "$tbmax")"
        printf -- '- Zona térmica más caliente: %s °C (%s)\n' "${zmax:-—}" "${zn:-—}"
        printf -- '- Estado térmico (thermalservice): %s\n' "${term:-no disponible}"
        if [[ "$cpu" == "-1.0" ]]; then printf -- '- CPU de la app: no medida (la app no estaba en marcha)\n'
        else printf -- '- CPU media de la app: %s %% de un núcleo\n' "$cpu"; fi
        printf -- '- Muestras con la app en primer plano: %s/%s · con la pantalla apagada: %s\n' "$frente" "$k" "$dormida"
        echo
        [[ -n "$veredicto_c" ]] && printf '**%s** consumo %s %%/h (umbral ≤ %s %%/h para el perfil %s).\n\n' \
            "$veredicto_c" "$consumo" "$UMBRAL" "$PERFIL"
        [[ -n "$veredicto_t" ]] && printf '**%s** batería a %s °C como máximo (umbral ≤ %s °C).\n\n' \
            "$veredicto_t" "$(grados "$tbmax")" "$UMBRAL_TEMP"
        if [[ "$carga" -gt 0 ]]; then
            printf '_⚠ En %s muestras el dispositivo estaba **cargándose**: el consumo no vale. Repite sin cable._\n\n' "$carga"
        fi
        if [[ "$frente" -lt "$k" && "$PERFIL" != "nada" ]]; then
            printf '_⚠ La app no estuvo en primer plano en todas las muestras (%s de %s)._\n\n' "$frente" "$k"
        fi
        if [[ "$l0" == "$l1" ]]; then
            printf '_El nivel no ha cambiado: prueba demasiado corta, batería simulada (emulador) o cargando._\n'
        fi
    } >"$resumen"
}

recoger() {
    local base="$1"
    if [[ -n "$(sh_glass "ls $REMOTO_CSV 2>/dev/null")" ]]; then :; else
        muere "no hay ninguna medición en el dispositivo ($REMOTO_CSV)."
    fi
    if [[ -z "$(sh_glass "ls $REMOTO_PARAR.hecho 2>/dev/null")" ]]; then
        sh_glass "touch $REMOTO_PARAR" >/dev/null
        info "Parando el muestreo del dispositivo…"
        local espera=0
        while [[ -z "$(sh_glass "ls $REMOTO_PARAR.hecho 2>/dev/null")" && $espera -lt 15 ]]; do sleep 1; espera=$((espera + 1)); done
    fi
    "${ADB[@]}" pull "$REMOTO_CSV" "$base.csv" >/dev/null 2>&1 || muere "no pude traer $REMOTO_CSV."
    local info
    info="$(sh_glass "cat $REMOTO_INFO 2>/dev/null")"
    sh_glass "rm -f $REMOTO_SH $REMOTO_CSV $REMOTO_PARAR $REMOTO_PARAR.hecho $REMOTO_INFO" >/dev/null
    resumir "$base.csv" "$base.md" "$info"
    titulo "Resumen"
    sed -e '1,2d' "$base.md" | sed 's/^/  /'
    echo
    ok "CSV:     $base.csv"
    ok "Resumen: $base.md"
}

nombre_base() {
    printf '%s/bateria-%s-%s%s-%s' "$SALIDA" "$(tr -c 'A-Za-z0-9_-' '_' <<<"$modelo" | sed 's/_*$//')" "$1" \
        "${ETIQUETA:+-$ETIQUETA}" "$(date +%H%M%S)"
}

# ---- --recoger -------------------------------------------------------------------------------
if [[ "$RECOGER" == 1 ]]; then
    perfil_remoto="$(sh_glass "grep -m1 '^PERFIL=' $REMOTO_SH 2>/dev/null" | sed 's/^PERFIL=//')"
    [[ -n "$perfil_remoto" ]] && PERFIL="$perfil_remoto"
    fijar_umbral
    recoger "$(nombre_base "$PERFIL")"
    exit 0
fi

# ---- arrancar ----------------------------------------------------------------------------------
titulo "Batería · $modelo ($SERIAL) · perfil $PERFIL · $MIN min"
if es_emulador; then nota "Es un EMULADOR: la batería es simulada; solo sirve para probar el script."; fi
if [[ "$PERFIL" != "nada" ]]; then exigir_app; fi
if [[ -n "$(sh_glass "ls $REMOTO_CSV 2>/dev/null")" && -z "$(sh_glass "ls $REMOTO_PARAR.hecho 2>/dev/null")" ]]; then
    muere "ya hay una medición en marcha en el dispositivo. Recógela con: $0 --recoger -s $SERIAL"
fi
bat="$(sh_glass dumpsys battery)"
estado="$(awk -F': ' '/^ *status:/ {print $2; exit}' <<<"$bat")"
enchufe="$(awk -F': ' '/^ *(AC|USB|Wireless) powered: true/ {print $1; exit}' <<<"$bat" | sed 's/^ *//')"
if [[ "$estado" == "2" || -n "$enchufe" ]]; then
    if [[ "$PERMITIR_CARGA" == 1 ]]; then
        aviso "El dispositivo se está cargando (${enchufe:-status 2}): el consumo no será real."
    elif [[ "$DESCONECTAR" == 1 ]]; then
        aviso "Ahora se está cargando (${enchufe:-status 2}): desconecta el cable en cuanto arranque."
    else
        fallo "El dispositivo se está cargando (${enchufe:-status 2}): el consumo saldría falseado."
        info "Usa adb por Wi-Fi:  adb tcpip 5555 && adb connect <IP>:5555  (y quita el cable),"
        info "o --desconectar para quitar el cable durante la prueba. --permitir-carga lo ignora."
        exit 1
    fi
fi

muestreador="$(mktemp -t yg-bateria.XXXXXX)"
trap 'rm -f "$muestreador"' EXIT
generar_muestreador >"$muestreador"
"${ADB[@]}" push "$muestreador" "$REMOTO_SH" >/dev/null 2>&1 || muere "no pude copiar el muestreador a $REMOTO_SH."
sh_glass "rm -f $REMOTO_PARAR.hecho" >/dev/null
sh_glass "echo 'Inicio $(date '+%Y-%m-%d %H:%M') · perfil $PERFIL · $MIN min · intervalo $INTERVALO s$(
    [[ "$PERFIL" == tipico ]] && printf ' · pregunta cada %s s' "$ASK_CADA")$(
    [[ "$PERFIL" == streaming ]] && printf ' · guion %s' "$GUION")' > $REMOTO_INFO" >/dev/null
"${ADB[@]}" shell "nohup sh $REMOTO_SH >/dev/null 2>&1 &" >/dev/null 2>&1
sleep 2
[[ -n "$(sh_glass "cat $REMOTO_CSV 2>/dev/null" | sed -n 2p)" ]] || sleep 3
[[ -n "$(sh_glass "cat $REMOTO_CSV 2>/dev/null" | sed -n 2p)" ]] || muere "el muestreador no ha escrito ninguna muestra en $REMOTO_CSV."
ok "Muestreo en marcha en el dispositivo ($REMOTO_CSV)."

if [[ "$DESCONECTAR" == 1 ]]; then
    info "Ya puedes desconectar el cable. Dentro de $MIN min (o antes, para cortar) ejecuta:"
    info "  $0 --recoger -s $SERIAL"
    exit 0
fi

# Sigue el progreso desde aquí; si adb se corta, el dispositivo sigue midiendo.
fin=$(( $(date +%s) + MIN * 60 + 5 ))
info "Termina hacia las $(date -r "$fin" '+%H:%M' 2>/dev/null || date -d "@$fin" '+%H:%M'). Ctrl+C deja de mirar (el dispositivo sigue; luego --recoger)."
while [[ $(date +%s) -lt $fin ]]; do
    sleep "$INTERVALO"
    ultima="$(sh_glass "tail -n 1 $REMOTO_CSV 2>/dev/null")"
    if [[ -z "$ultima" ]]; then
        aviso "$(date +%H:%M) sin conexión con el dispositivo (sigue midiendo solo)."
        continue
    fi
    IFS=, read -r _ nivel tb _ _ _ _ _ zona _ _ _ _ pantalla frente <<<"$ultima"
    info "$(date +%H:%M)  nivel ${nivel:-?} %  ·  batería $(awk -v t="${tb:-0}" 'BEGIN{printf "%.1f", t/10}') °C  ·  zona máx ${zona:-?} °C  ·  pantalla ${pantalla:-?}  ·  app delante ${frente:-?}"
done
while [[ -z "$(sh_glass "ls $REMOTO_PARAR.hecho 2>/dev/null")" ]]; do
    [[ $(date +%s) -lt $((fin + INTERVALO + 30)) ]] || break
    sleep 2
done
recoger "$(nombre_base "$PERFIL")"
