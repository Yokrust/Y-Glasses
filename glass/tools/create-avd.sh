#!/usr/bin/env bash
# Crea el AVD "glass_ee2": Android 8.1 (API 27) sin Google APIs, 640×360 a 240 dpi, como la Glass EE2.
set -euo pipefail
cd "$(dirname "$0")/.." && source tools/env.sh
NAME=glass_ee2
IMG="system-images;android-27;default;arm64-v8a"
echo no | "$ANDROID_HOME/cmdline-tools/latest/bin/avdmanager" create avd -n "$NAME" -k "$IMG" --force >/dev/null
CFG="$HOME/.android/avd/$NAME.avd/config.ini"
set_cfg() { grep -v "^$1=" "$CFG" > "$CFG.tmp" || true; echo "$1=$2" >> "$CFG.tmp"; mv "$CFG.tmp" "$CFG"; }
set_cfg hw.lcd.width 640
set_cfg hw.lcd.height 360
set_cfg hw.lcd.density 240
set_cfg hw.keyboard yes          # Espacio/flechas/Esc simulan los gestos del touchpad
set_cfg hw.camera.back emulated   # escena virtual; usa "webcam0" para la cámara del Mac
set_cfg hw.camera.front none
set_cfg hw.audioInput yes
set_cfg hw.ramSize 2048
set_cfg showDeviceFrame no
echo "AVD $NAME listo ($CFG)"
