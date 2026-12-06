#!/data/data/com.termux/files/usr/bin/bash
set -e
AAPT2_PATH="$(which aapt2 || true)"
if [ -z "$AAPT2_PATH" ]; then
  echo "[!] Установите: pkg install aapt2"
  exit 1
fi
gradle assembleDebug -Pandroid.aapt2FromMavenOverride="$AAPT2_PATH" --no-daemon
echo "[OK] APK собран: app/build/outputs/apk/debug/app-debug.apk"
