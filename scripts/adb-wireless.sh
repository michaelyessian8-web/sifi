#!/usr/bin/env bash
set -euo pipefail

ADB="${ADB:-adb}"
PORT="${PORT:-5555}"
PAIR_ADDRESS=""
PAIR_CODE=""
CONNECT_ADDRESS=""
FROM_USB=0

usage() {
    cat <<'EOF'
Set up adb over Wi-Fi for an Android TV.

Usage:
  scripts/adb-wireless.sh [options]

Options:
  --from-usb              Ask the USB-connected TV to listen on tcpip PORT.
  --port PORT             tcpip port used with --from-usb (default 5555).
  --pair HOST:PORT        Pair Android 11+ wireless debugging.
  --pair-code CODE        Six-digit pairing code.
  --connect HOST[:PORT]   Run adb connect (default port 5555).
  -h, --help              Show this help.

Examples:
  scripts/adb-wireless.sh --from-usb
  scripts/adb-wireless.sh --pair 192.168.1.42:37123 --pair-code 123456 \
      --connect 192.168.1.42:5555
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --from-usb)
            FROM_USB=1
            ;;
        --port)
            [[ $# -ge 2 ]] || { echo "Missing port" >&2; exit 2; }
            PORT="$2"
            shift
            ;;
        --pair)
            [[ $# -ge 2 ]] || { echo "Missing HOST:PORT" >&2; exit 2; }
            PAIR_ADDRESS="$2"
            shift
            ;;
        --pair-code)
            [[ $# -ge 2 ]] || { echo "Missing code" >&2; exit 2; }
            PAIR_CODE="$2"
            shift
            ;;
        --connect)
            [[ $# -ge 2 ]] || { echo "Missing HOST[:PORT]" >&2; exit 2; }
            CONNECT_ADDRESS="$2"
            shift
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            echo "Unknown option: $1" >&2
            usage >&2
            exit 2
            ;;
    esac
    shift
done

if ! command -v "$ADB" >/dev/null 2>&1; then
    echo "adb was not found. Install Android platform-tools first." >&2
    exit 1
fi

if [[ -n "$PAIR_ADDRESS" ]]; then
    [[ -n "$PAIR_CODE" ]] || { echo "--pair requires --pair-code" >&2; exit 2; }
    "$ADB" pair "$PAIR_ADDRESS" "$PAIR_CODE"
fi

if [[ $FROM_USB -eq 1 ]]; then
    "$ADB" -d tcpip "$PORT"
    TV_IP="$("$ADB" -d shell ip -f inet addr show wlan0 2>/dev/null \
        | awk '/inet / { sub(/\/.*/, "", $2); print $2; exit }')"
    if [[ -n "$TV_IP" ]]; then
        CONNECT_ADDRESS="${TV_IP}:$PORT"
        echo "TV Wi-Fi address: $CONNECT_ADDRESS"
    else
        echo "Could not read the TV's wlan0 address."
        echo "Find it in the TV network settings, then run:"
        echo "  adb connect <tv-ip>:$PORT"
    fi
fi

if [[ -n "$CONNECT_ADDRESS" ]]; then
    if [[ "$CONNECT_ADDRESS" != *:* ]]; then
        CONNECT_ADDRESS="$CONNECT_ADDRESS:5555"
    fi
    "$ADB" connect "$CONNECT_ADDRESS"
fi

"$ADB" devices
