# shellcheck shell=bash
# Funciones compartidas por tools/glass-bench-*.sh y tools/glass-report.sh.
# No se ejecuta: se carga con `source` DESPUÉS de glass-common.sh. Compatible con bash 3.2 (macOS).

# Carpeta de resultados por defecto: fuera del repositorio, una por día.
dir_resultados_defecto() {
    printf '%s/%s\n' "${YG_BENCH_DIR:-$HOME/Y-Glasses-mediciones}" "$(date +%Y-%m-%d)"
}

# Milisegundos desde 1970 (date de macOS no tiene %N: se usa perl, que viene con el sistema).
ahora_ms() {
    local t
    t="$(date +%s%3N 2>/dev/null || true)"
    if [[ "$t" =~ ^[0-9]{13}$ ]]; then printf '%s\n' "$t"; return; fi
    perl -MTime::HiRes=time -e 'printf("%d\n", time() * 1000)'
}

# Pasa "2026-12-17 15:30:16,937" (asctime del log del servidor, hora local) a ms desde 1970.
asctime_a_ms() {
    perl -MTime::Local=timelocal -e '
        my ($Y,$M,$D,$h,$m,$s,$ms) = $ARGV[0] =~ /^(\d+)-(\d+)-(\d+) (\d+):(\d+):(\d+)[,.](\d+)/ or exit 1;
        printf("%d\n", timelocal($s,$m,$h,$D,$M-1,$Y) * 1000 + $ms);' "$1"
}

# Tamaño en bytes de un archivo (0 si no existe), para leer solo lo que se añade a un log.
tamano() { if [[ -f "$1" ]]; then wc -c <"$1" | tr -d ' '; else echo 0; fi; }

# Escribe en la salida estándar lo que se ha añadido a $1 desde el byte $2.
desde_byte() { tail -c "+$(($2 + 1))" "$1" 2>/dev/null || true; }

# Convierte líneas "respuesta" del log del servidor en campos separados por \037 (US, no es
# espacio en blanco: `read` no junta los campos vacíos como haría con tabuladores):
#   hora  sesion  total_ms  stt_ms  vlm_first_token_ms  vlm_ms  modelo  memoria  texto
# Formato de la línea (yglass_server/session.py, `_run`):
#   2026-12-17 15:30:16,937 INFO yglass_server.session: [8e15f5f5] '¿Qué…?' → 1 ms · mock · memoria=0 {'vlm_first_token_ms': 0, …} used_image=true frame_bytes=48004 …
# Los tiempos que no aparecen (stt_ms en las preguntas por texto) quedan vacíos. Los campos
# clave=valor que siguen a los timings no se leen aquí (los resume glass-report.sh).
filtrar_respuestas() {
    awk '
    function campo(nombre,   r) {
        if (match(timings, "\x27" nombre "\x27: [0-9]+")) {
            r = substr(timings, RSTART, RLENGTH); sub(/.*: /, "", r); return r
        }
        return ""
    }
    / INFO yglass_server\.session: \[[^]]+\] .* → [0-9]+ ms · .* · memoria=[0-9]+ \{/ {
        hora = $1 " " $2
        s = $0; sub(/^.* INFO yglass_server\.session: \[/, "", s)
        sesion = s; sub(/\].*$/, "", sesion)
        sub(/^[^]]*\] /, "", s)
        timings = s; sub(/^.* memoria=[0-9]+ /, "", timings)
        resto = s; sub(/ → [0-9]+ ms · .*$/, "", resto)            # texto entre comillas (repr)
        texto = resto; gsub(/^[\x27"]|[\x27"]$/, "", texto); gsub(/\037/, " ", texto)
        cola = s; sub(/^.* → [0-9]+ ms · /, "", cola)
        modelo = cola; sub(/ · memoria=.*$/, "", modelo)
        memoria = cola; sub(/^.* · memoria=/, "", memoria); sub(/ .*$/, "", memoria)
        printf "%s\037%s\037%s\037%s\037%s\037%s\037%s\037%s\037%s\n", hora, sesion, campo("total_ms"), campo("stt_ms"),
               campo("vlm_first_token_ms"), campo("vlm_ms"), modelo, memoria, texto
    }'
}

# Estadísticas de una columna numérica (una cifra por línea en la entrada; ignora vacíos).
# Salida: "n mediana p90 max min media" (p90 por rango más cercano) o "0" si no hay datos.
estadisticas() {
    { grep -E '^-?[0-9]+(\.[0-9]+)?$' || true; } | sort -n | awk '
        { v[++n] = $1; s += $1 }
        END {
            if (n == 0) { print 0; exit }
            med = (n % 2) ? v[(n + 1) / 2] : (v[n / 2] + v[n / 2 + 1]) / 2
            k = int(0.9 * n); if (k < 0.9 * n) k++; if (k < 1) k = 1
            printf "%d %.0f %.0f %.0f %.0f %.0f\n", n, med, v[k], v[n], v[1], s / n
        }'
}

# Fila de tabla markdown con las estadísticas de una columna: "| nombre | n | mediana | p90 | max | min |".
fila_estadisticas() {
    local nombre="$1" st
    st="$(estadisticas)"
    if [[ "$st" == "0" ]]; then
        printf '| %s | 0 | — | — | — | — |\n' "$nombre"
    else
        # shellcheck disable=SC2086
        set -- $st
        printf '| %s | %s | %s | %s | %s | %s |\n' "$nombre" "$1" "$2" "$3" "$4" "$5"
    fi
}

# Escapa un campo para CSV (comillas dobles si hace falta).
csv() {
    local v="$1"
    if [[ "$v" == *[\",]* ]]; then v="\"${v//\"/\"\"}\""; fi
    printf '%s' "$v"
}

# Texto con las comillas simples escapadas para meterlo entre '…' en `adb shell`.
comillas_shell() {
    local q="'\\''"
    printf "'%s'" "${1//\'/$q}"
}

# Comprueba que Y-Glasses está instalada en el dispositivo elegido.
exigir_app() {
    [[ -n "$(sh_glass pm path "$PAQUETE")" ]] ||
        muere "Y-Glasses ($PAQUETE) no está instalada en $SERIAL. Instálala con tools/glass-install.sh."
}
