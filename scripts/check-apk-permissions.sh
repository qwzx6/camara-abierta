#!/usr/bin/env bash
# Comprueba el APK FINAL que se va a publicar como artifact:
#   1. Que no declare ningún permiso de red (INTERNET incluido), aunque venga de una librería.
#   2. Que declare CAMERA y que la firma sea válida; muestra el certificado firmante.
set -euo pipefail

if [ "$#" -lt 1 ]; then
  echo "Uso: $0 <ruta-del-apk>" >&2
  exit 2
fi
APK="$1"

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK" ] || [ ! -d "$SDK" ]; then
  echo "ERROR: no se encuentra ANDROID_HOME ni ANDROID_SDK_ROOT." >&2
  exit 1
fi

AAPT2="$(find "$SDK/build-tools" -maxdepth 2 -type f -name aapt2 | sort -V | tail -n 1)"
if [ -z "$AAPT2" ] || [ ! -x "$AAPT2" ]; then
  echo "ERROR: no se encuentra aapt2 en $SDK/build-tools." >&2
  exit 1
fi

echo "APK: $APK"
echo "aapt2: $AAPT2"
echo "--- Permisos declarados en el APK final (AndroidManifest.xml compilado) ---"
PERMS="$("$AAPT2" dump permissions "$APK" | tr -d '\r')"
echo "$PERMS"

FORBIDDEN='android\.permission\.(INTERNET|ACCESS_NETWORK_STATE|ACCESS_WIFI_STATE|CHANGE_NETWORK_STATE|CHANGE_WIFI_STATE|NEARBY_WIFI_DEVICES|REQUEST_NETWORK_STATE)'
if echo "$PERMS" | grep -Eq "$FORBIDDEN"; then
  echo >&2
  echo "ERROR: el APK final contiene permisos de red. La compilación se rechaza." >&2
  exit 1
fi

if ! echo "$PERMS" | grep -q "android.permission.CAMERA"; then
  echo "ERROR: el APK final no declara android.permission.CAMERA." >&2
  exit 1
fi

echo "OK: el APK final no declara INTERNET ni ningún permiso de red."

APKSIGNER="$(dirname "$AAPT2")/apksigner"
if [ -x "$APKSIGNER" ]; then
  echo "--- Firma del APK ---"
  "$APKSIGNER" verify --print-certs "$APK" | sed -n '1,12p'
fi

echo "--- Bibliotecas nativas del procesado ---"
LIBS="$(unzip -l "$APK" | awk '{print $4}' | grep -E '^lib/[^/]+/libnitid_core\.so$' || true)"
echo "$LIBS"
for abi in arm64-v8a armeabi-v7a; do
  if ! echo "$LIBS" | grep -qx "lib/$abi/libnitid_core.so"; then
    echo "ERROR: el APK no incluye libnitid_core.so para $abi." >&2
    exit 1
  fi
done
echo "OK: el APK incluye libnitid_core.so para arm64-v8a y armeabi-v7a."

echo "--- Modelo de IA local y runtime LiteRT ---"
ASSETS="$(unzip -l "$APK" | awk '{print $4}' | grep -E '^assets/models/zerodce_512\.tflite$' || true)"
echo "$ASSETS"
if ! echo "$ASSETS" | grep -qx "assets/models/zerodce_512.tflite"; then
  echo "ERROR: el APK no incluye el modelo de IA local assets/models/zerodce_512.tflite." >&2
  exit 1
fi
AI_LIBS="$(unzip -l "$APK" | awk '{print $4}' | grep -E '^lib/[^/]+/libtensorflowlite_jni\.so$' || true)"
echo "$AI_LIBS"
for abi in arm64-v8a armeabi-v7a; do
  if ! echo "$AI_LIBS" | grep -qx "lib/$abi/libtensorflowlite_jni.so"; then
    echo "ERROR: el APK no incluye el runtime LiteRT para $abi." >&2
    exit 1
  fi
done
echo "OK: el APK incluye el modelo Zero-DCE y LiteRT para arm64-v8a y armeabi-v7a."

echo "--- Resumen del paquete ---"
"$AAPT2" dump badging "$APK" | grep -E "^(package|sdkVersion|targetSdkVersion|application-label|launchable-activity):" || true
