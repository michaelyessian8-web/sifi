#!/usr/bin/env bash
set -euo pipefail

# Starts (or restarts) the background watcher that keeps Downloads updated
# with the newest CI-built APKs after every successful push build.
# Run this once on the phone/Termux; after that, Downloads update themselves
# while Termux keeps running. No local build is ever performed.

REPO_DIR="$(cd "$(dirname "$0")/.." && pwd)"
PIDFILE="$HOME/.sifi-apk-watch.pid"
LOGFILE="$HOME/sifi-apk-watch.log"
INTERVAL="${1:-60}"

if [[ -f "$PIDFILE" ]]; then
    OLD_PID="$(cat "$PIDFILE" 2>/dev/null || true)"
    if [[ -n "$OLD_PID" ]] && kill -0 "$OLD_PID" 2>/dev/null; then
        kill "$OLD_PID" 2>/dev/null || true
        sleep 1
    fi
fi

if command -v termux-wake-lock >/dev/null 2>&1; then
    termux-wake-lock || true
fi

cd "$REPO_DIR"
nohup scripts/prepare-apks.sh --watch --interval "$INTERVAL" >>"$LOGFILE" 2>&1 &
echo $! >"$PIDFILE"

echo "Sifi APK watcher started (pid $(cat "$PIDFILE"), every ${INTERVAL}s)."
echo "Downloads will update automatically after each successful push build."
echo "Log: $LOGFILE"
