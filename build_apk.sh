#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
if [[ -n "${ANDROID_SDK_ROOT:-}" ]]; then
    SDK_DIR="${ANDROID_SDK_ROOT}"
elif [[ -n "${ANDROID_HOME:-}" ]]; then
    SDK_DIR="${ANDROID_HOME}"
elif [[ -d "${HOME}/Library/Android/sdk" ]]; then
    SDK_DIR="${HOME}/Library/Android/sdk"
else
    SDK_DIR="${HOME}/Android/Sdk"
fi
BUILD_TOOLS="${SDK_DIR}/build-tools/36.1.0"
if [[ ! -d "${BUILD_TOOLS}" ]]; then
    BUILD_TOOLS="$(ls -d "${SDK_DIR}"/build-tools/* | sort -V | tail -n 1)"
fi
ANDROID_JAR="${SDK_DIR}/platforms/android-36.1/android.jar"
if [[ ! -f "${ANDROID_JAR}" ]]; then
    ANDROID_JAR="$(ls "${SDK_DIR}"/platforms/android-*/android.jar | sort -V | tail -n 1)"
fi

AAPT2="${BUILD_TOOLS}/aapt2"
D8="${BUILD_TOOLS}/d8"
ZIPALIGN="${BUILD_TOOLS}/zipalign"
APKSIGNER="${BUILD_TOOLS}/apksigner"

BUILD_DIR="${SCRIPT_DIR}/build"
GEN_DIR="${BUILD_DIR}/gen"
CLASSES_DIR="${BUILD_DIR}/classes"
DEX_DIR="${BUILD_DIR}/dex"
RES_ZIP="${BUILD_DIR}/res.zip"
UNALIGNED_APK="${BUILD_DIR}/unaligned.apk"
ALIGNED_APK="${BUILD_DIR}/aligned.apk"
OUTPUT_APK="${SCRIPT_DIR}/kandao-multistreamer.apk"
KEYSTORE="${SCRIPT_DIR}/debug.keystore"

echo "[*] SDK:         ${SDK_DIR}"
echo "[*] Build-Tools: ${BUILD_TOOLS}"
echo "[*] android.jar: ${ANDROID_JAR}"

rm -rf "${BUILD_DIR}"
mkdir -p "${GEN_DIR}" "${CLASSES_DIR}" "${DEX_DIR}"

echo "[1/6] Compilando recursos con aapt2..."
"${AAPT2}" compile --dir "${SCRIPT_DIR}/res" -o "${RES_ZIP}"

echo "[2/6] Enlazando recursos y Manifest con aapt2..."
"${AAPT2}" link \
    -o "${UNALIGNED_APK}" \
    -I "${ANDROID_JAR}" \
    --manifest "${SCRIPT_DIR}/AndroidManifest.xml" \
    --min-sdk-version 28 \
    --target-sdk-version 29 \
    --java "${GEN_DIR}" \
    "${RES_ZIP}"

echo "[3/6] Compilando fuentes Java (javac --release 8)..."
JAVA_SOURCES=()
while IFS= read -r f; do
    JAVA_SOURCES+=("$f")
done < <(find "${SCRIPT_DIR}/src" "${GEN_DIR}" -name '*.java')

javac --release 8 \
    -Xlint:-options \
    -classpath "${ANDROID_JAR}" \
    -d "${CLASSES_DIR}" \
    "${JAVA_SOURCES[@]}"

echo "[4/6] Generando classes.dex con d8 (--min-api 28)..."
CLASS_FILES=()
while IFS= read -r f; do
    CLASS_FILES+=("$f")
done < <(find "${CLASSES_DIR}" -name '*.class')

"${D8}" \
    --min-api 28 \
    --lib "${ANDROID_JAR}" \
    --output "${DEX_DIR}" \
    "${CLASS_FILES[@]}"

echo "[5/6] Empaquetando classes.dex y alineando APK con zipalign..."
(cd "${DEX_DIR}" && zip -q -u "${UNALIGNED_APK}" classes.dex)
"${ZIPALIGN}" -f -p 4 "${UNALIGNED_APK}" "${ALIGNED_APK}"

if [[ ! -f "${KEYSTORE}" ]]; then
    echo "[*] Generando debug.keystore..."
    keytool -genkeypair \
        -v \
        -keystore "${KEYSTORE}" \
        -storepass android \
        -alias androiddebugkey \
        -keypass android \
        -keyalg RSA \
        -keysize 2048 \
        -validity 10000 \
        -dname "CN=Android Debug,O=KandaoMultiStreamer,C=US"
fi

echo "[6/6] Firmando APK con apksigner..."
"${APKSIGNER}" sign \
    --ks "${KEYSTORE}" \
    --ks-key-alias androiddebugkey \
    --ks-pass pass:android \
    --key-pass pass:android \
    --v1-signing-enabled true \
    --v2-signing-enabled true \
    --v3-signing-enabled true \
    --min-sdk-version 28 \
    --out "${OUTPUT_APK}" \
    "${ALIGNED_APK}"

echo "[+] APK generado exitosamente: ${OUTPUT_APK}"
ls -lh "${OUTPUT_APK}"
