#!/usr/bin/env bash
# Diagnóstico de unas Google Glass EE2 por adb. SOLO LEE: no instala, no cambia nada.
#
# Uso:  tools/glass-doctor.sh [-s SERIAL]
#
# Revisa: adb autorizado, modelo y build (frente a la última oficial), device owner / MDM,
# bootloader y verified boot, batería y temperatura, espacio libre, red y estado de Y-Glasses.
# Guía: docs/glass-ee2-setup.md
set -euo pipefail

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=glass-common.sh
source "$DIR/glass-common.sh"

uso() { awk 'NR==1 {next} /^#/ {sub(/^# ?/, ""); print; next} {exit}' "$0"; }

SERIAL_PEDIDO=""
while [[ $# -gt 0 ]]; do
    case "$1" in
        -s) [[ $# -ge 2 ]] || muere "-s necesita un número de serie"; SERIAL_PEDIDO="$2"; shift 2 ;;
        -h|--help) uso; exit 0 ;;
        *) uso >&2; muere "opción desconocida: $1" ;;
    esac
done

AVISOS=0
PROBLEMAS=0
av() { aviso "$@"; AVISOS=$((AVISOS + 1)); }
pr() { fallo "$@"; PROBLEMAS=$((PROBLEMAS + 1)); }

buscar_adb

# ---- 1. adb ------------------------------------------------------------------------------------
titulo "Conexión adb"
info "adb: $("${ADB[@]}" version | head -1)"
elegir_dispositivo "$SERIAL_PEDIDO"
case "$ADB_ESTADO" in
    device) ok "Dispositivo $SERIAL conectado y autorizado." ;;
    unauthorized)
        pr "Dispositivo $SERIAL NO autorizado."
        info "Mira el HUD de la Glass: debe aparecer el aviso 'Allow USB debugging?' con la huella"
        info "RSA de este ordenador; acéptalo con un toque en el touchpad. Si no aparece:"
        info "  adb kill-server && adb devices   (y vuelve a conectar el cable)"
        info "Si sigue sin aparecer y la Glass tiene MDM, puede que adb esté bloqueado por política."
        exit 1 ;;
    offline)
        pr "Dispositivo $SERIAL 'offline'. Reconecta el cable o reinicia adb: adb kill-server"
        exit 1 ;;
    *)
        pr "Estado de adb inesperado: '$ADB_ESTADO'."
        exit 1 ;;
esac
if es_emulador; then
    nota "Es un EMULADOR: los resultados de hardware (bootloader, batería…) no son los de la Glass."
fi

# ---- 2. Modelo y build -------------------------------------------------------------------------
titulo "Modelo y sistema"
fabricante="$(prop ro.product.manufacturer)"
modelo="$(prop ro.product.model)"
dispositivo="$(prop ro.product.device)"
android="$(prop ro.build.version.release)"
sdk="$(prop ro.build.version.sdk)"
build_id="$(prop ro.build.id)"
build_tipo="$(prop ro.build.type)"
build_tags="$(prop ro.build.tags)"
parche="$(prop ro.build.version.security_patch)"
huella="$(prop ro.build.fingerprint)"
info "Modelo:        $fabricante $modelo ($dispositivo)"
info "Android:       $android (API $sdk)"
info "Build:         $build_id  [$build_tipo, $build_tags]"
info "Parche seg.:   $parche"
info "Huella:        $huella"

if [[ "$modelo" == *Glass* ]]; then
    ok "Es una Glass ($modelo)."
else
    av "El modelo no parece una Glass EE2 ('$modelo')."
fi
if [[ "$sdk" == "27" ]]; then
    ok "Android 8.1 (API 27), lo esperado en la EE2."
else
    av "API $sdk: la EE2 de fábrica trae Android 8.1 (API 27). La app pide minSdk 27."
fi
if [[ "$build_id" == "$BUILD_OFICIAL" ]]; then
    ok "Build $build_id: es la última imagen oficial."
else
    av "Build '$build_id' distinta de la última oficial ($BUILD_OFICIAL)."
    info "Puede ser una versión anterior (actualízala con Android Flash Tool) o una imagen"
    info "modificada por un integrador/MDM. Ver docs/glass-ee2-setup.md, 'Flashear la imagen oficial'."
fi
if [[ "$build_tipo" != "user" || "$build_tags" != "release-keys" ]]; then
    av "Build '$build_tipo'/'$build_tags': las de fábrica son 'user'/'release-keys'."
fi

# ---- 3. Device owner / MDM ---------------------------------------------------------------------
titulo "Administración del dispositivo (MDM)"
dp="$(sh_glass dumpsys device_policy)"
if [[ -z "$dp" ]]; then
    av "No se pudo leer 'dumpsys device_policy'."
else
    owner="$(grep -A3 -E '^ *Device Owner' <<<"$dp" | grep -oE 'ComponentInfo\{[^}]*\}|package=[^ ]+' | head -1 || true)"
    perfil="$(grep -A3 -E '^ *Profile Owner' <<<"$dp" | grep -oE 'ComponentInfo\{[^}]*\}|package=[^ ]+' | head -1 || true)"
    admins="$(grep -oE 'admin=ComponentInfo\{[^}]*\}' <<<"$dp" | sort -u || true)"
    if [[ -n "$owner" ]]; then
        pr "HAY UN DEVICE OWNER: $owner"
        info "La Glass está gestionada por un MDM: puede bloquear adb, la instalación de apps o el"
        info "cambio de launcher, y un restablecimiento de fábrica puede volver a inscribirla."
        info "Pide al vendedor que la dé de baja en su consola MDM ANTES de nada."
    else
        ok "Sin device owner."
    fi
    if [[ -n "$perfil" ]]; then
        av "Hay un profile owner: $perfil"
    fi
    if [[ -n "$admins" ]]; then
        av "Administradores de dispositivo activos:"
        while IFS= read -r a; do info "  $a"; done <<<"$admins"
    else
        ok "Sin administradores de dispositivo activos."
    fi
fi
paquetes="$(sh_glass pm list packages)"
mdm="$(grep -iE 'proceedix|teamviewer|ubimax|frontline|augmentir|upskill|skylight|airwatch|workspaceone|soti|mobicontrol|intune|hexnode|42gears|surelock|esper|scalefusion|knox|mdm' <<<"$paquetes" | sed 's/^package://' || true)"
if [[ -n "$mdm" ]]; then
    av "Paquetes que parecen de MDM o software empresarial de Glass:"
    while IFS= read -r p; do info "  $p"; done <<<"$mdm"
else
    ok "No se ven paquetes conocidos de MDM (Proceedix, TeamViewer Frontline, Augmentir…)."
fi
n_paquetes="$(grep -c '^package:' <<<"$paquetes" || true)"
info "Paquetes instalados: $n_paquetes ($(sh_glass pm list packages -3 | grep -c '^package:' || true) de terceros)"

# ---- 4. Bootloader y verified boot -------------------------------------------------------------
titulo "Bootloader y arranque verificado"
vb="$(prop ro.boot.verifiedbootstate)"
bloqueado="$(prop ro.boot.flash.locked)"
estado_vb="$(prop ro.boot.vbmeta.device_state)"
verity="$(prop ro.boot.veritymode)"
info "verifiedbootstate=${vb:-?}  flash.locked=${bloqueado:-?}  device_state=${estado_vb:-?}  veritymode=${verity:-?}"
info "ro.secure=$(prop ro.secure)  ro.debuggable=$(prop ro.debuggable)  ro.adb.secure=$(prop ro.adb.secure)"
case "$vb" in
    green)  ok "Arranque verificado 'green': bootloader bloqueado e imagen firmada por Google." ;;
    yellow) av "Arranque verificado 'yellow': bloqueado pero con una clave propia (imagen no oficial)." ;;
    orange) av "Arranque verificado 'orange': BOOTLOADER DESBLOQUEADO. Se puede reflashear; la imagen"
            info "puede no ser la oficial. Para dejarla de fábrica: Android Flash Tool y volver a bloquear." ;;
    red)    pr "Arranque verificado 'red': la imagen no pasó la verificación." ;;
    "")     av "No se pudo leer ro.boot.verifiedbootstate." ;;
    *)      av "Estado de arranque desconocido: $vb" ;;
esac
if [[ "$bloqueado" == "0" || "$estado_vb" == "unlocked" ]]; then
    av "El bootloader figura como DESBLOQUEADO."
fi
if [[ -n "$(sh_glass 'command -v su')" ]]; then
    av "Hay un binario 'su': la Glass tiene root (no viene así de fábrica)."
fi

# ---- 5. Batería y temperatura ------------------------------------------------------------------
titulo "Batería y temperatura"
bat="$(sh_glass dumpsys battery)"
nivel="$(awk -F': ' '/^ *level:/ {print $2; exit}' <<<"$bat")"
temp="$(awk -F': ' '/^ *temperature:/ {print $2; exit}' <<<"$bat")"
salud="$(awk -F': ' '/^ *health:/ {print $2; exit}' <<<"$bat")"
estado_bat="$(awk -F': ' '/^ *status:/ {print $2; exit}' <<<"$bat")"
usb="$(awk -F': ' '/^ *USB powered:/ {print $2; exit}' <<<"$bat")"
ac="$(awk -F': ' '/^ *AC powered:/ {print $2; exit}' <<<"$bat")"
if [[ "$nivel" =~ ^[0-9]+$ ]]; then
    info "Nivel ${nivel} %  ·  estado ${estado_bat:-?} (2=cargando, 3=descargando, 4=sin cargar, 5=llena)  ·  USB=${usb:-?} AC=${ac:-?}"
    if [[ "$nivel" -lt 20 ]]; then av "Batería baja (${nivel} %): cárgala antes de flashear o de pruebas largas."
    else ok "Batería ${nivel} %."; fi
    if [[ "${salud:-2}" != "2" ]]; then av "Salud de la batería: código $salud (2 = buena)."; fi
fi
if [[ "$temp" =~ ^-?[0-9]+$ ]]; then
    grados="$((temp / 10)).$((temp % 10))"
    info "Temperatura de la batería: ${grados} °C"
    if [[ "$temp" -ge 450 ]]; then
        av "Batería a ${grados} °C: caliente. La cámara y el Wi-Fi continuos calientan la Glass; déjala enfriar."
    else
        ok "Temperatura normal."
    fi
fi
zonas="$(sh_glass 'for z in /sys/class/thermal/thermal_zone*; do [ -r $z/temp ] && echo "$(cat $z/type 2>/dev/null) $(cat $z/temp)"; done')"
if [[ -n "$zonas" ]]; then
    max="$(awk '{t=$2; if (t>1000) t=t/1000; if (t>m) {m=t; n=$1}} END {if (m>0) printf "%s %.0f", n, m}' <<<"$zonas")"
    [[ -n "$max" ]] && info "Zona térmica más caliente: ${max% *} = ${max##* } °C"
fi

# ---- 6. Espacio ---------------------------------------------------------------------------------
titulo "Almacenamiento"
df_data="$(sh_glass df -h /data | tail -1)"
[[ -n "$df_data" ]] && info "/data: $df_data"
libre_kb="$(sh_glass df -k /data | tail -1 | awk '{print $4}')"
if [[ "$libre_kb" =~ ^[0-9]+$ ]]; then
    if [[ "$libre_kb" -lt 204800 ]]; then
        pr "Menos de 200 MB libres en /data: la instalación puede fallar (INSTALL_FAILED_INSUFFICIENT_STORAGE)."
    else
        ok "$((libre_kb / 1024)) MB libres en /data."
    fi
fi

# ---- 7. Red y hora -----------------------------------------------------------------------------
titulo "Red y hora"
wifi="$(sh_glass dumpsys wifi | grep -m1 -E '^Wi-Fi is' || true)"
[[ -n "$wifi" ]] && info "$wifi"
ip_glass="$(sh_glass ip -f inet addr show wlan0 | awk '/inet / {print $2; exit}')"
if [[ -n "$ip_glass" ]]; then
    ok "IP de la Glass (wlan0): $ip_glass"
else
    av "wlan0 sin IP: la Glass no está conectada a una Wi-Fi (o la interfaz tiene otro nombre)."
fi
hora_glass="$(sh_glass date +%s)"
if [[ "$hora_glass" =~ ^[0-9]+$ ]]; then
    desfase=$(( $(date +%s) - hora_glass )); desfase=${desfase#-}
    if [[ "$desfase" -gt 300 ]]; then
        av "La hora de la Glass difiere ${desfase} s de la del Mac: wss:// (TLS) fallará con certificados 'no válidos aún'."
    else
        ok "Hora sincronizada (desfase ${desfase} s)."
    fi
fi

# ---- 8. Y-Glasses ------------------------------------------------------------------------------
titulo "Y-Glasses ($PAQUETE)"
ruta="$(sh_glass pm path "$PAQUETE")"
if [[ -z "$ruta" ]]; then
    info "No instalada. Instálala con: tools/glass-install.sh"
else
    pkg="$(sh_glass dumpsys package "$PAQUETE")"
    ver="$(awk -F= '/versionName=/ {print $2; exit}' <<<"$pkg")"
    ok "Instalada (versión ${ver:-?})."
    for permiso in CAMERA RECORD_AUDIO; do
        if grep -q "android.permission.$permiso: granted=true" <<<"$pkg"; then
            ok "Permiso $permiso concedido."
        else
            av "Permiso $permiso NO concedido: adb shell pm grant $PAQUETE android.permission.$permiso"
        fi
    done
    if grep -A5 'enabledComponents:' <<<"$pkg" | grep -q 'dev.yglasses.app.HomeLauncher'; then
        info "Alias de launcher (HomeLauncher): ACTIVADO"
    else
        info "Alias de launcher (HomeLauncher): desactivado (por defecto)"
    fi
fi
home="$(sh_glass cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME | tail -1)"
[[ -n "$home" ]] && info "Pantalla principal actual (HOME): $home"

# ---- Resumen -----------------------------------------------------------------------------------
titulo "Resumen"
if [[ "$PROBLEMAS" -gt 0 ]]; then
    fallo "$PROBLEMAS problema(s) y $AVISOS aviso(s). Revisa los ✘ antes de seguir."
elif [[ "$AVISOS" -gt 0 ]]; then
    aviso "$AVISOS aviso(s), ningún problema grave."
else
    ok "Todo en orden."
fi
nota "Este diagnóstico solo ha leído datos; no ha cambiado nada en el dispositivo."
