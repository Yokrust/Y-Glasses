# shellcheck shell=bash
# Funciones compartidas por tools/glass-*.sh. No se ejecuta: se carga con `source`.

# ---- salida ------------------------------------------------------------------------------------
if [[ -t 1 && -z "${NO_COLOR:-}" ]]; then
    C_OK=$'\e[32m'; C_WARN=$'\e[33m'; C_ERR=$'\e[31m'; C_DIM=$'\e[2m'; C_B=$'\e[1m'; C_0=$'\e[0m'
else
    C_OK=''; C_WARN=''; C_ERR=''; C_DIM=''; C_B=''; C_0=''
fi
titulo() { printf '\n%s== %s ==%s\n' "$C_B" "$*" "$C_0"; }
ok()     { printf '  %s✔%s %s\n' "$C_OK" "$C_0" "$*"; }
aviso()  { printf '  %s⚠ %s%s\n' "$C_WARN" "$*" "$C_0"; }
fallo()  { printf '  %s✘ %s%s\n' "$C_ERR" "$*" "$C_0"; }
info()   { printf '  %s\n' "$*"; }
nota()   { printf '  %s%s%s\n' "$C_DIM" "$*" "$C_0"; }
muere()  { printf '%sError: %s%s\n' "$C_ERR" "$*" "$C_0" >&2; exit 1; }

# ---- adb ---------------------------------------------------------------------------------------
# Busca adb en el PATH o en el SDK (tools/env.sh lo añade al PATH).
buscar_adb() {
    if command -v adb >/dev/null 2>&1; then
        ADB=(adb)
    elif [[ -n "${ANDROID_HOME:-}" && -x "$ANDROID_HOME/platform-tools/adb" ]]; then
        ADB=("$ANDROID_HOME/platform-tools/adb")
    elif [[ -x /opt/homebrew/share/android-commandlinetools/platform-tools/adb ]]; then
        ADB=(/opt/homebrew/share/android-commandlinetools/platform-tools/adb)
    else
        muere "no encuentro adb. Ejecuta 'source tools/env.sh' desde glass/ o instala platform-tools."
    fi
}

# Elige el dispositivo: -s SERIAL, $ANDROID_SERIAL o el único conectado. Deja el estado en
# ADB_ESTADO (device, unauthorized, offline…) sin abortar, para que el diagnóstico lo explique.
elegir_dispositivo() {
    local pedido="${1:-${ANDROID_SERIAL:-}}" lista serial estado n
    lista="$("${ADB[@]}" devices | tail -n +2 | awk 'NF>=2 {print $1, $2}')" || muere "adb devices falló"
    if [[ -z "$lista" ]]; then
        fallo "No hay ningún dispositivo conectado."
        info "Comprueba el cable USB-C (que sea de datos, no solo de carga), que la depuración USB"
        info "esté activada en la Glass y prueba con: adb kill-server && adb devices"
        exit 1
    fi
    if [[ -n "$pedido" ]]; then
        estado="$(awk -v s="$pedido" '$1==s {print $2}' <<<"$lista")"
        [[ -n "$estado" ]] || muere "el dispositivo '$pedido' no está en 'adb devices'."
        serial="$pedido"
    else
        n="$(wc -l <<<"$lista" | tr -d ' ')"
        if [[ "$n" -gt 1 ]]; then
            printf 'Hay %s dispositivos conectados:\n%s\n' "$n" "$lista" >&2
            muere "elige uno con -s SERIAL (o exporta ANDROID_SERIAL)."
        fi
        serial="$(awk '{print $1}' <<<"$lista")"
        estado="$(awk '{print $2}' <<<"$lista")"
    fi
    SERIAL="$serial"
    ADB_ESTADO="$estado"
    ADB+=(-s "$SERIAL")
}

# Ejecuta un comando en el dispositivo; quita los \r y nunca hace fallar al script.
sh_glass() { "${ADB[@]}" shell "$@" 2>/dev/null | tr -d '\r' || true; }
prop() { sh_glass getprop "$1"; }

# true si el dispositivo es un emulador (el compartido de desarrollo, por ejemplo).
es_emulador() {
    [[ "$SERIAL" == emulator-* || "$(prop ro.kernel.qemu)" == "1" || "$(prop ro.boot.qemu)" == "1" ]]
}

# Paquete de la app.
PAQUETE="dev.yglasses"
ACTIVIDAD="$PAQUETE/.MainActivity"
HOME_ALIAS="$PAQUETE/dev.yglasses.app.HomeLauncher"
# Última imagen oficial publicada por Google para la Glass EE2.
BUILD_OFICIAL="OPM1.221111.001"
