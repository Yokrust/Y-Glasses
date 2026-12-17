# Funciones y rutas compartidas por install.sh, uninstall.sh y status.sh (se carga con `.`).
# shellcheck shell=bash disable=SC2034  # variables que usan los scripts que lo cargan

LABEL=dev.yglasses.server
MACOS_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
SERVER_DIR=$(cd "$MACOS_DIR/../.." && pwd -P)
ENV_FILE=$SERVER_DIR/.env
DOMAIN=gui/$(id -u)
SERVICE=$DOMAIN/$LABEL
PLIST_DST=$HOME/Library/LaunchAgents/$LABEL.plist
LOG_DIR=$HOME/Library/Logs/yglasses
LOG_FILE=$LOG_DIR/server.log

DRY_RUN=${DRY_RUN:-0}

say() { printf '%s\n' "$*"; }
warn() { printf 'AVISO: %s\n' "$*" >&2; }
die() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }

# Ejecuta un comando, o solo lo muestra con --dry-run.
run() {
    if [ "$DRY_RUN" = 1 ]; then
        printf '+'; printf ' %q' "$@"; printf '\n'
    else
        "$@"
    fi
}

# Valor de una variable en server/.env, leído igual que load_dotenv() de app.py: la primera
# línea `CLAVE=valor` con valor no vacío (sin espacios ni comillas en los extremos).
# Ojo: devuelve secretos (YGLASS_TOKEN); quien lo llame no debe imprimirlo.
env_value() {
    [ -f "$ENV_FILE" ] || return 0
    KEY=$1 awk '
        {
            line = $0
            gsub(/^[ \t\r]+|[ \t\r]+$/, "", line)
            if (line == "" || substr(line, 1, 1) == "#") next
            eq = index(line, "=")
            if (eq == 0) next
            key = substr(line, 1, eq - 1)
            gsub(/^[ \t]+|[ \t]+$/, "", key)
            if (key != ENVIRON["KEY"]) next
            value = substr(line, eq + 1)
            gsub(/^[ \t]+|[ \t]+$/, "", value)
            gsub(/^"+|"+$/, "", value)
            q = "\047"
            gsub("^" q "+|" q "+$", "", value)
            if (value != "") { print value; exit }
        }' "$ENV_FILE"
}

service_loaded() { launchctl print "$SERVICE" >/dev/null 2>&1; }

# Valor de EnvironmentVariables.<clave> en un plist (vacío si no está).
plist_env() { plutil -extract "EnvironmentVariables.$2" raw -o - "$1" 2>/dev/null || true; }

# Calcula HEALTH_URL (/health en local) según el puerto y si .env activa TLS, y deja en
# CURL_TLS las opciones de curl para el certificado. Sin subshell, para conservar el array.
health_url() {
    local port=$1 cert
    CURL_TLS=()
    cert=$(env_value YGLASS_SSL_CERTFILE)
    if [ -n "$cert" ]; then
        case $cert in
            "~"/*) cert=$HOME/${cert#\~/} ;;
            /*) ;;
            *) cert=$SERVER_DIR/$cert ;;
        esac
        if [ -f "$cert" ]; then CURL_TLS=(--cacert "$cert"); else CURL_TLS=(--insecure); fi
        HEALTH_URL=https://127.0.0.1:$port/health
    else
        HEALTH_URL=http://127.0.0.1:$port/health
    fi
}

# Pide HEALTH_URL una vez e imprime la respuesta; devuelve el código de salida de curl.
# Antes hay que llamar a health_url (fuera de $(...), o las variables se pierden).
# (La expansión ${a[@]+...} evita el "unbound variable" de bash 3.2 con arrays vacíos.)
health_once() {
    curl -fsS --max-time 3 ${CURL_TLS[@]+"${CURL_TLS[@]}"} "$HEALTH_URL"
}
