#!/data/data/com.termux/files/usr/bin/bash
set -e

AAPT2_PATH="$(which aapt2 || true)"
if [ -z "$AAPT2_PATH" ]; then
  echo "[!] Не найден aapt2. Установите: pkg install aapt2"
  exit 1
fi

if [ ! -f "local.properties" ]; then
  if [ -n "$ANDROID_HOME" ]; then
    echo "sdk.dir=$ANDROID_HOME" > local.properties
  elif [ -d "$HOME/android-sdk" ]; then
    echo "sdk.dir=$HOME/android-sdk" > local.properties
  else
    echo "[!] Укажите путь к Android SDK в local.properties"
    exit 1
  fi
fi

echo "[*] Termux aapt2: $AAPT2_PATH"
gradle assembleDebug -Pandroid.aapt2FromMavenOverride="$AAPT2_PATH" --no-daemon
echo ""
echo "[OK] APK собран: app/build/outputs/apk/debug/app-debug.apk"
