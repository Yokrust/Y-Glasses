#!/usr/bin/env bash
# Instala Y-Glasses en unas Glass EE2 reales, la configura y la lanza.
#
# Uso:  tools/glass-install.sh [opciones] [APK]
#
#   APK                 APK a instalar. Por defecto, la de app/build/outputs/apk/<variante>/.
#   --debug | --release Variante a instalar si no se da APK (por defecto: debug).
#   --build             Compila antes la variante con Gradle.
#   --server URL        URL del servidor (ws://… o wss://…), tal cual.
#   --server auto       Detecta la IP de este Mac en la LAN (es lo que se hace por defecto).
#   --no-server         No toca la URL guardada en la Glass.
#   --port N            Puerto con --server auto (por defecto 8000).
#   --token T           Añade ?token=T con --server auto (o exporta YGLASS_TOKEN).
#   --wss               Usa wss:// con --server auto (servidor con TLS).
#   --launcher          Activa Y-Glasses como pantalla principal (HOME).
#   --no-launcher       Desactiva el launcher y devuelve la Glass a su pantalla principal.
#   --reinstall         Desinstala antes (borra los ajustes de la app). Hace falta al cambiar
#                       de firma, p. ej. de debug a release.
#   --no-logcat         No sigue el logcat al terminar.
#   --allow-emulator    Permite instalar en un emulador (por defecto se niega: es compartido).
#   -s SERIAL           Dispositivo concreto (o exporta ANDROID_SERIAL).
#
# Ejemplos:
#   tools/glass-install.sh --token "$YGLASS_TOKEN"
#   tools/glass-install.sh --release --build --server wss://192.168.1.50:8000/ws?token=abc --launcher
# Guía: docs/glass-ee2-setup.md
set -euo pipefail

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
GLASS_DIR="$(cd "$DIR/.." && pwd)"
# shellcheck source=glass-common.sh
source "$DIR/glass-common.sh"

uso() { awk 'NR==1 {next} /^#/ {sub(/^# ?/, ""); print; next} {exit}' "$0"; }

VARIANTE="debug"
APK=""
COMPILAR=0
SERVIDOR="auto"
PUERTO="8000"
TOKEN="${YGLASS_TOKEN:-}"
ESQUEMA="ws"
LAUNCHER=""          # "", on, off
REINSTALAR=0
LOGCAT=1
PERMITIR_EMULADOR=0
SERIAL_PEDIDO=""

necesita() { [[ $# -ge 2 && -n "$2" ]] || muere "$1 necesita un valor"; }
while [[ $# -gt 0 ]]; do
    case "$1" in
        --debug) VARIANTE="debug"; shift ;;
        --release) VARIANTE="release"; shift ;;
        --build) COMPILAR=1; shift ;;
        --server) necesita "$@"; SERVIDOR="$2"; shift 2 ;;
        --no-server) SERVIDOR=""; shift ;;
        --port) necesita "$@"; PUERTO="$2"; shift 2 ;;
        --token) necesita "$@"; TOKEN="$2"; shift 2 ;;
        --wss) ESQUEMA="wss"; shift ;;
        --launcher) LAUNCHER="on"; shift ;;
        --no-launcher) LAUNCHER="off"; shift ;;
        --reinstall) REINSTALAR=1; shift ;;
        --no-logcat) LOGCAT=0; shift ;;
        --allow-emulator) PERMITIR_EMULADOR=1; shift ;;
        -s) necesita "$@"; SERIAL_PEDIDO="$2"; shift 2 ;;
        -h|--help) uso; exit 0 ;;
        -*) uso >&2; muere "opción desconocida: $1" ;;
        *) [[ -z "$APK" ]] || muere "solo se admite una APK"; APK="$1"; shift ;;
    esac
done
[[ "$PUERTO" =~ ^[0-9]+$ ]] || muere "--port debe ser un número"

# ---- IP de este ordenador en la LAN ------------------------------------------------------------
ip_local() {
    local iface ip=""
    if [[ "$(uname)" == "Darwin" ]]; then
        iface="$(route -n get default 2>/dev/null | awk '/interface:/ {print $2; exit}')" || true
        [[ -n "$iface" ]] && ip="$(ipconfig getifaddr "$iface" 2>/dev/null || true)"
        [[ -n "$ip" ]] || ip="$(ipconfig getifaddr en0 2>/dev/null || ipconfig getifaddr en1 2>/dev/null || true)"
    else
        ip="$(ip -4 route get 1.1.1.1 2>/dev/null | awk '{for (i=1; i<NF; i++) if ($i=="src") {print $(i+1); exit}}')" || true
    fi
    printf '%s' "$ip"
}

# Prefijo /24 de una IP (a.b.c), para avisar si Mac y Glass están en redes distintas.
red24() { awk -F. '{print $1"."$2"."$3}' <<<"${1%/*}"; }

# ---- 0. Dispositivo ----------------------------------------------------------------------------
buscar_adb
titulo "Dispositivo"
elegir_dispositivo "$SERIAL_PEDIDO"
case "$ADB_ESTADO" in
    device) ok "$SERIAL: $(prop ro.product.model) · Android $(prop ro.build.version.release) · $(prop ro.build.id)" ;;
    unauthorized) muere "$SERIAL no está autorizado: acepta el aviso de depuración USB en el HUD de la Glass." ;;
    *) muere "$SERIAL está '$ADB_ESTADO'. Reconecta el cable o ejecuta: adb kill-server" ;;
esac
if es_emulador && [[ "$PERMITIR_EMULADOR" -eq 0 ]]; then
    muere "$SERIAL es un emulador. Este script es para la Glass real (el emulador es compartido y
       otra firma lo rompería). Para el emulador usa './gradlew installDebug', o --allow-emulator."
fi
sdk="$(prop ro.build.version.sdk)"
if [[ "$sdk" =~ ^[0-9]+$ && "$sdk" -lt 27 ]]; then
    muere "la app necesita Android 8.1 (API 27) o superior."
fi

# ---- 1. APK ------------------------------------------------------------------------------------
titulo "APK"
# (sin ${VAR^}: el bash de macOS es el 3.2)
tarea=":app:assemble$(tr '[:lower:]' '[:upper:]' <<<"${VARIANTE:0:1}")${VARIANTE:1}"
if [[ -z "$APK" ]]; then
    if [[ "$COMPILAR" -eq 1 ]]; then
        info "Compilando con Gradle ($tarea)…"
        # shellcheck source=env.sh
        (cd "$GLASS_DIR" && source tools/env.sh && ./gradlew --quiet "$tarea") || muere "falló la compilación"
    fi
    APK="$GLASS_DIR/app/build/outputs/apk/$VARIANTE/app-$VARIANTE.apk"
fi
[[ -f "$APK" ]] || muere "no existe $APK. Compílala con --build o: (cd glass && ./gradlew $tarea)"
tam="$(du -k "$APK" | awk '{printf "%.1f MB", $1/1024}')"
ok "$APK ($tam)"

# ---- 2. Instalación ----------------------------------------------------------------------------
titulo "Instalación"
if [[ "$REINSTALAR" -eq 1 && -n "$(sh_glass pm path "$PAQUETE")" ]]; then
    info "Desinstalando la versión anterior (se pierden sus ajustes)…"
    "${ADB[@]}" uninstall "$PAQUETE" >/dev/null || aviso "no se pudo desinstalar"
fi
# -r: reemplaza si ya está; -g: concede todos los permisos de tiempo de ejecución.
if ! salida="$("${ADB[@]}" install -r -g "$APK" 2>&1)"; then
    fallo "adb install falló:"
    printf '%s\n' "$salida" | sed 's/^/    /'
    case "$salida" in
        *INSTALL_FAILED_UPDATE_INCOMPATIBLE*|*"signatures do not match"*)
            info "La APK instalada está firmada con otra clave (¿debug frente a release?)."
            info "Repite con --reinstall (borra los ajustes de la app)." ;;
        *INSTALL_FAILED_INSUFFICIENT_STORAGE*) info "Falta espacio: tools/glass-doctor.sh te dice cuánto queda." ;;
        *INSTALL_FAILED_USER_RESTRICTED*|*INSTALL_FAILED_VERIFICATION_FAILURE*|*"not allowed"*)
            info "Una política del dispositivo bloquea la instalación: casi seguro un MDM. Ejecuta tools/glass-doctor.sh." ;;
        *INSTALL_FAILED_OLDER_SDK*) info "La Glass tiene un Android anterior a 8.1." ;;
    esac
    exit 1
fi
ok "Instalada."
for permiso in CAMERA RECORD_AUDIO; do
    if "${ADB[@]}" shell pm grant "$PAQUETE" "android.permission.$permiso" >/dev/null 2>&1; then
        ok "Permiso $permiso concedido."
    else
        aviso "No se pudo conceder $permiso por adb; la app lo pedirá al arrancar."
    fi
done

# ---- 3. Servidor -------------------------------------------------------------------------------
titulo "Servidor"
URL=""
if [[ "$SERVIDOR" == "auto" ]]; then
    ip="$(ip_local)"
    if [[ -z "$ip" ]]; then
        aviso "No pude detectar la IP de este ordenador en la LAN; no cambio la URL. Usa --server URL."
    else
        URL="$ESQUEMA://$ip:$PUERTO/ws"
        [[ -n "$TOKEN" ]] && URL="$URL?token=$TOKEN"
        info "IP de este ordenador: $ip"
        ip_glass="$(sh_glass ip -f inet addr show wlan0 | awk '/inet / {print $2; exit}')"
        if [[ -z "$ip_glass" ]]; then
            aviso "La Glass no tiene IP en wlan0: conéctala a la Wi-Fi (docs/glass-ee2-setup.md)."
        elif [[ "$(red24 "$ip_glass")" != "$(red24 "$ip")" ]]; then
            aviso "La Glass ($ip_glass) y este ordenador ($ip) parecen estar en redes distintas."
        else
            ok "Glass en la misma red ($ip_glass)."
        fi
        if [[ -z "$TOKEN" ]]; then
            aviso "Sin token: el servidor en la LAN debería arrancar con YGLASS_TOKEN (y aquí --token)."
        fi
    fi
elif [[ -n "$SERVIDOR" ]]; then
    URL="$SERVIDOR"
fi
if [[ -n "$URL" ]]; then
    re_url='^wss?://[^[:space:]"'"'"']+$'
    [[ "$URL" =~ $re_url ]] || muere "URL no válida: '$URL' (debe empezar por ws:// o wss://, sin espacios ni comillas)"
    # Comprobación desde este ordenador del endpoint /health del servidor.
    if command -v curl >/dev/null 2>&1; then
        hp="${URL#*://}"; hp="${hp%%/*}"; hp="${hp%%\?*}"
        esquema_http="http"; [[ "$URL" == wss://* ]] && esquema_http="https"
        if curl -fsS -k --max-time 3 "$esquema_http://$hp/health" >/dev/null 2>&1; then
            ok "El servidor responde en $esquema_http://$hp/health"
        else
            aviso "El servidor no responde en $esquema_http://$hp/health. ¿Está arrancado con YGLASS_HOST=0.0.0.0?"
        fi
    fi
    ok "URL: ${URL%%\?token=*}${TOKEN:+?token=…}"
fi

# ---- 4. Launcher -------------------------------------------------------------------------------
if [[ -n "$LAUNCHER" ]]; then
    titulo "Pantalla principal"
    if [[ "$LAUNCHER" == "on" ]]; then
        "${ADB[@]}" shell pm enable "$HOME_ALIAS" >/dev/null || muere "no se pudo activar $HOME_ALIAS"
        if "${ADB[@]}" shell cmd package set-home-activity "$HOME_ALIAS" 2>&1 | grep -qi "success"; then
            ok "Y-Glasses es ahora la pantalla principal."
        else
            aviso "Alias activado, pero 'cmd package set-home-activity' no funcionó. Método oficial:"
            info "  adb shell am start -a android.intent.action.MAIN -c android.intent.category.HOME"
            info "  y en el selector del HUD elige Y-Glasses con el touchpad y luego 'Always'."
        fi
        nota "Para revertirlo: tools/glass-install.sh --no-launcher --no-server   (o: adb shell pm disable $HOME_ALIAS)"
    else
        "${ADB[@]}" shell pm disable "$HOME_ALIAS" >/dev/null || muere "no se pudo desactivar $HOME_ALIAS"
        ok "Launcher de Y-Glasses desactivado: vuelve la pantalla principal de la Glass."
    fi
fi

# ---- 5. Arranque -------------------------------------------------------------------------------
titulo "Arranque"
if [[ -n "$URL" ]]; then
    # La URL ya está validada (sin comillas ni espacios): se puede entrecomillar para el shell remoto.
    "${ADB[@]}" shell "am start -n $ACTIVIDAD --es server_url '$URL'" >/dev/null
else
    "${ADB[@]}" shell am start -n "$ACTIVIDAD" >/dev/null
fi
ok "Y-Glasses lanzada. Toca el touchpad para preguntar."
nota "Prueba sin micro: adb -s $SERIAL shell \"am start -n $ACTIVIDAD --es ask '¿Qué estoy viendo?'\""

# ---- 6. Logcat ---------------------------------------------------------------------------------
if [[ "$LOGCAT" -eq 1 ]]; then
    titulo "Logcat (tags YG.*, OkHttpGlassLink, AndroidSpeaker y crashes de AndroidRuntime) · Ctrl+C para salir"
    sleep 1
    # logcat no admite comodines en los tags: se filtra aquí. -T 300: las últimas líneas y luego en vivo.
    "${ADB[@]}" logcat -v time -T 300 \
        | grep --line-buffered -E '^[0-9-]+ [0-9:.]+ ([VDIWEF]/(YG\.[A-Za-z0-9_.]+|OkHttpGlassLink|AndroidSpeaker)|E/AndroidRuntime) *\(' \
        || true
fi
