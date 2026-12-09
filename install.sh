#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APK_PATH="${SCRIPT_DIR}/kandao-multistreamer.apk"
ADB_ARGS=()

if [[ $# -ge 1 && -n "$1" ]]; then
    ADB_ARGS=(-s "$1")
fi

if [[ ! -f "${APK_PATH}" ]]; then
    echo "[*] APK no encontrado, compilando primero..."
    "${SCRIPT_DIR}/build_apk.sh"
fi

echo "[1/3] Instalando APK en el dispositivo ADB..."
adb "${ADB_ARGS[@]}" install -r -g "${APK_PATH}"
adb "${ADB_ARGS[@]}" shell pm grant com.kandao.multistreamer android.permission.READ_LOGS 2>/dev/null || true
adb "${ADB_ARGS[@]}" shell pm grant com.kandao.multistreamer android.permission.WRITE_SECURE_SETTINGS 2>/dev/null || true

echo "[2/3] Iniciando servicio MultiStreamService..."
adb "${ADB_ARGS[@]}" shell am start-foreground-service \
    -n com.kandao.multistreamer/.MultiStreamService

echo "[3/3] Listo. Verificá la Web UI en http://<IP-KANDAO>:8088/"
