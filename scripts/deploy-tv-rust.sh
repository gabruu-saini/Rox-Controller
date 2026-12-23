#!/usr/bin/env bash
set -euo pipefail

TV="${1:-192.168.1.6:5555}"
DIR="$(cd "$(dirname "$0")" && pwd)"

echo "Connecting to $TV ..."
adb connect "$TV"

ABI="$(adb -s "$TV" shell getprop ro.product.cpu.abi | tr -d '\r\n')"
echo "Detected TV ABI: $ABI"
case "$ABI" in
  arm64-v8a)  BIN="$DIR/tvd-aarch64" ;;
  armeabi-v7a|armeabi) BIN="$DIR/tvd-armv7" ;;
  *) echo "Unsupported ABI: $ABI"; exit 1 ;;
esac

echo "Pushing $(basename "$BIN") -> /data/local/tmp/tvd ..."
adb -s "$TV" push "$BIN" /data/local/tmp/tvd
adb -s "$TV" shell "chmod 755 /data/local/tmp/tvd && /data/local/tmp/tvd --selftest && pkill -x tvd 2>/dev/null || true"

echo "Installing AtvHome-smart.apk ..."
adb -s "$TV" install -r "$DIR/AtvHome-smart.apk"

echo "Restarting PhoneService ..."
adb -s "$TV" shell "am force-stop com.kulwant.atvhome && am start -a android.intent.action.MAIN -c android.intent.category.HOME -p com.kulwant.atvhome"
sleep 3

echo "Checking tvd process and log ..."
adb -s "$TV" shell "ps -A | grep tvd || true; tail -n 10 /data/local/tmp/tvd.log 2>/dev/null || true"
