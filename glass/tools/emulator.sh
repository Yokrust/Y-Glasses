#!/usr/bin/env bash
# Arranca el emulador glass_ee2 si no hay ninguno corriendo y espera a que termine de arrancar.
# Varias sesiones pueden compartirlo: cada módulo instala un paquete distinto.
set -euo pipefail
cd "$(dirname "$0")/.." && source tools/env.sh
if adb devices | grep -q '^emulator-'; then echo "emulador ya en marcha"; exit 0; fi
[ -d "$HOME/.android/avd/glass_ee2.avd" ] || tools/create-avd.sh
nohup emulator -avd glass_ee2 -no-snapshot-save -no-boot-anim -gpu auto "$@" > /tmp/yglasses-emulator.log 2>&1 &
adb wait-for-device
until [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; do sleep 2; done
adb reverse tcp:8000 tcp:8000 >/dev/null 2>&1 || true  # localhost:8000 en el emulador → servidor del Mac
echo "emulador listo: $(adb devices | grep emulator- | cut -f1)"
