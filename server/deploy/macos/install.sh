#!/bin/bash
# Instala el servidor Y-Glasses como LaunchAgent de usuario (arranca al iniciar sesión y se
# reinicia si se cae). Ver server/README.md → "Ejecutar como servicio".
#
#   deploy/macos/install.sh [--lan] [--port N] [--extra NOMBRE]... [--uv RUTA]
#                           [--dry-run] [--output ARCHIVO] [--no-wait]
#
#   --lan          Escucha en 0.0.0.0 (red local). Exige YGLASS_TOKEN en server/.env.
#                  Sin --lan escucha en 127.0.0.1 aunque .env diga otra cosa.
#   --port N       Puerto (por defecto YGLASS_PORT de .env, o 8000).
#   --extra X      Extra de uv que hay que instalar (whisper, postgres). Se añaden solos:
#                  whisper si .env tiene YGLASS_STT=faster-whisper, postgres si tiene
#                  YGLASS_DATABASE_URL.
#   --uv RUTA      Ruta de uv (por defecto la del PATH, ~/.local/bin/uv o Homebrew).
#   --dry-run      Muestra el plist generado y los comandos, sin cambiar nada.
#   --output F     Solo genera el plist en F (validado con plutil) y termina.
#   --no-wait      No espera a que /health responda.
#
# Se revierte con deploy/macos/uninstall.sh.
set -euo pipefail

# shellcheck source=common.sh
. "$(dirname "${BASH_SOURCE[0]}")/common.sh"

LAN=0 PORT="" UV="" OUTPUT="" WAIT=1
EXTRAS=()
while [ $# -gt 0 ]; do
    case $1 in
        --lan) LAN=1 ;;
        --port) PORT=${2:?--port necesita un número}; shift ;;
        --port=*) PORT=${1#*=} ;;
        --extra) EXTRAS+=("${2:?--extra necesita un nombre}"); shift ;;
        --extra=*) EXTRAS+=("${1#*=}") ;;
        --uv) UV=${2:?--uv necesita una ruta}; shift ;;
        --uv=*) UV=${1#*=} ;;
        --dry-run) DRY_RUN=1 ;;
        --output) OUTPUT=${2:?--output necesita un archivo}; shift ;;
        --output=*) OUTPUT=${1#*=} ;;
        --no-wait) WAIT=0 ;;
        -h | --help) awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "$0"; exit 0 ;;
        *) die "opción desconocida: $1 (ver --help)" ;;
    esac
    shift
done

[ "$(uname -s)" = Darwin ] || die "esto es para macOS; en Linux usa deploy/linux/yglasses.service o Docker"
[ -f "$SERVER_DIR/pyproject.toml" ] || die "no encuentro $SERVER_DIR/pyproject.toml"
case $SERVER_DIR in
    */.claude/worktrees/*) warn "instalando desde un worktree ($SERVER_DIR): si se borra, el servicio deja de funcionar. Mejor desde el checkout principal." ;;
esac
case $SERVER_DIR in
    "$HOME"/Desktop/* | "$HOME"/Documents/* | "$HOME"/Downloads/*)
        warn "el repo está en una carpeta protegida por la privacidad de macOS (Escritorio/Documentos/Descargas): un LaunchAgent puede no tener permiso para leerla." ;;
esac

# --- uv ---------------------------------------------------------------------------------
if [ -z "$UV" ]; then
    UV=$(command -v uv || true)
    for c in "$HOME/.local/bin/uv" /opt/homebrew/bin/uv /usr/local/bin/uv; do
        [ -n "$UV" ] && break
        [ -x "$c" ] && UV=$c
    done
fi
[ -n "$UV" ] && [ -x "$UV" ] || die "no encuentro uv (instálalo o pásalo con --uv RUTA)"
UV=$(cd "$(dirname "$UV")" && pwd -P)/$(basename "$UV")

# --- .env, host y puerto ----------------------------------------------------------------
if [ -f "$ENV_FILE" ]; then
    [ "$(stat -f %Lp "$ENV_FILE")" = 600 ] || warn ".env tiene permisos $(stat -f %Lp "$ENV_FILE"); contiene secretos: chmod 600 $ENV_FILE"
else
    warn "no existe $ENV_FILE: el servicio arrancará con backends mock (cp .env.example .env)"
fi

if [ "$LAN" = 1 ]; then
    [ -f "$ENV_FILE" ] || die "--lan exige $ENV_FILE con YGLASS_TOKEN"
    token=$(env_value YGLASS_TOKEN)
    [ -n "$token" ] || die "--lan exige YGLASS_TOKEN en .env. Genera uno con: echo \"YGLASS_TOKEN=\$(openssl rand -hex 16)\" >> $ENV_FILE"
    [ "${#token}" -ge 16 ] || warn "YGLASS_TOKEN tiene menos de 16 caracteres; usa openssl rand -hex 16"
    unset token
    [ -n "$(env_value YGLASS_SSL_CERTFILE)" ] || warn "sin TLS el token viaja en claro por la wifi (ver README → HTTPS y wss://)"
    HOST=0.0.0.0
else
    HOST=127.0.0.1
    env_host=$(env_value YGLASS_HOST)
    if [ -n "$env_host" ] && [ "$env_host" != 127.0.0.1 ]; then
        warn ".env pide YGLASS_HOST=$env_host, pero sin --lan el servicio solo escucha en 127.0.0.1"
    fi
fi

[ -n "$PORT" ] || PORT=$(env_value YGLASS_PORT)
[ -n "$PORT" ] || PORT=8000
[[ $PORT =~ ^[0-9]+$ ]] && [ "$PORT" -ge 1 ] && [ "$PORT" -le 65535 ] || die "puerto no válido: $PORT"

# --- extras -----------------------------------------------------------------------------
[ "$(env_value YGLASS_STT)" = faster-whisper ] && EXTRAS+=(whisper)
[ -n "$(env_value YGLASS_DATABASE_URL)" ] && EXTRAS+=(postgres)
EXTRA_ARGS=()
seen=" "
for e in ${EXTRAS[@]+"${EXTRAS[@]}"}; do
    case $seen in *" $e "*) continue ;; esac
    seen="$seen$e "
    EXTRA_ARGS+=(--extra "$e")
done

# --- plist ------------------------------------------------------------------------------
PROGRAM=(/bin/sh "$MACOS_DIR/run.sh" "$UV" run ${EXTRA_ARGS[@]+"${EXTRA_ARGS[@]}"} yglass-server)
SERVICE_PATH="$(dirname "$UV"):/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"

xml_escape() { sed -e 's/&/\&amp;/g' -e 's/</\&lt;/g' -e 's/>/\&gt;/g' <<<"$1"; }

PROGRAM_XML=""
for arg in "${PROGRAM[@]}"; do
    PROGRAM_XML+="        <string>$(xml_escape "$arg")</string>"$'\n'
done

TMP_PLIST=$(mktemp -t yglasses-plist)
trap 'rm -f "$TMP_PLIST"' EXIT

# Sustitución literal (sin expresiones regulares ni escapes) con awk + ENVIRON.
P_LABEL=$LABEL P_PROGRAM_ARGUMENTS=${PROGRAM_XML%$'\n'} \
P_SERVER_DIR=$(xml_escape "$SERVER_DIR") P_PATH=$(xml_escape "$SERVICE_PATH") \
P_HOST=$HOST P_PORT=$PORT P_LOG_FILE=$(xml_escape "$LOG_FILE") \
P_LOG_MAX_BYTES=10485760 P_LOG_KEEP=3 \
awk '
    function replace_all(s, find, repl,    out, i) {
        out = ""
        while ((i = index(s, find)) > 0) {
            out = out substr(s, 1, i - 1) repl
            s = substr(s, i + length(find))
        }
        return out s
    }
    BEGIN { n = split("LABEL PROGRAM_ARGUMENTS SERVER_DIR PATH HOST PORT LOG_FILE LOG_MAX_BYTES LOG_KEEP", keys, " ") }
    # El comentario de cabecera de la plantilla ("no se carga tal cual") no va al plist final.
    !done && /^<!--$/ { skip = 1 }
    skip { if (/^-->$/) { skip = 0; done = 1 }; next }
    {
        line = $0
        for (k = 1; k <= n; k++) line = replace_all(line, "__" keys[k] "__", ENVIRON["P_" keys[k]])
        print line
    }' "$MACOS_DIR/$LABEL.plist" >"$TMP_PLIST"

if grep -n '__[A-Z_]*__' "$TMP_PLIST" >&2; then die "quedan marcadores sin sustituir en el plist"; fi
plutil -lint -s "$TMP_PLIST" >/dev/null || { plutil -lint "$TMP_PLIST" >&2; die "el plist generado no es válido"; }

if [ -n "$OUTPUT" ]; then
    cp "$TMP_PLIST" "$OUTPUT"
    say "Plist generado y validado: $OUTPUT"
    exit 0
fi

say "Servicio:   $LABEL ($SERVICE)"
say "Servidor:   $SERVER_DIR (lee $ENV_FILE)"
say "uv:         $UV"
say "Escucha en: $HOST:$PORT$([ "$LAN" = 1 ] && echo '  (red local, con token)')"
say "Extras:     ${EXTRA_ARGS[*]:-(ninguno)}"
say "Log:        $LOG_FILE (rota a partir de 10 MiB, guarda 3)"
say "Plist:      $PLIST_DST"

if [ "$DRY_RUN" = 1 ]; then
    say ""
    say "--- plist que se instalaría ---"
    cat "$TMP_PLIST"
    say "--- comandos ---"
fi

# --- instalar ---------------------------------------------------------------------------
run mkdir -p "$LOG_DIR" "$(dirname "$PLIST_DST")"
run chmod 700 "$LOG_DIR" # el log puede llevar transcripciones y respuestas
run "$UV" sync --project "$SERVER_DIR" --locked --inexact ${EXTRA_ARGS[@]+"${EXTRA_ARGS[@]}"}

if service_loaded; then # reinstalar: hay que descargar el plist anterior
    run launchctl bootout "$SERVICE" || true
    if [ "$DRY_RUN" = 0 ]; then
        for _ in $(seq 1 20); do service_loaded || break; sleep 0.5; done
        service_loaded && die "no se pudo parar el servicio anterior ($SERVICE)"
    fi
fi

if [ "$DRY_RUN" = 0 ]; then
    in_use=$(lsof -nP -iTCP:"$PORT" -sTCP:LISTEN -Fc 2>/dev/null | sed -n 's/^c//p' | sort -u | paste -sd, - || true)
    [ -z "$in_use" ] || warn "el puerto $PORT ya está en uso por: $in_use. El servicio fallará hasta que quede libre."
fi

run install -m 644 "$TMP_PLIST" "$PLIST_DST"
run launchctl enable "$SERVICE"
run launchctl bootstrap "$DOMAIN" "$PLIST_DST"
run launchctl kickstart "$SERVICE"

[ "$DRY_RUN" = 1 ] && { say ""; say "(--dry-run: no se ha cambiado nada)"; exit 0; }

say ""
say "Instalado. Estado: $MACOS_DIR/status.sh · Desinstalar: $MACOS_DIR/uninstall.sh"
[ "$WAIT" = 1 ] || exit 0

# Con Whisper, el primer arranque descarga y carga el modelo: puede tardar varios minutos.
health_url "$PORT"
say "Esperando a $HEALTH_URL (hasta 120 s)…"
for _ in $(seq 1 60); do
    if out=$(health_once 2>/dev/null); then
        say "OK $HEALTH_URL → $out"
        exit 0
    fi
    sleep 2
done
warn "/health aún no responde. Mira el log: tail -f $LOG_FILE (o $MACOS_DIR/status.sh)"
exit 0
