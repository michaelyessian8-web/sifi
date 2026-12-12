#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ADB="${ADB:-adb}"
PACKAGE="com.sifirepeater.receiver"
APK=""
SERIAL="${ANDROID_SERIAL:-}"
MODE="auto"
WIRELESS=""
PAIR_ADDRESS=""
PAIR_CODE=""
BUILD=0
LAUNCH=1
REPO="${SIFI_REPO:-michaelyessian8-web/sifi}"
ARTIFACT_NAME="sifi-debug-apks"

usage() {
    cat <<'EOF'
Sideload the Sifi Receiver app on an Android TV.

By default this downloads the receiver APK from the latest successful
"Build APKs" GitHub Actions run. It never runs Gradle or builds the APK
locally unless you explicitly pass --build.

Usage:
  scripts/install-tv.sh [options]

Options:
  --wired                 Use the TV connected by USB (adb -d).
  --wireless HOST[:PORT]  Connect to a TV over Wi-Fi (default port 5555).
  --pair HOST:PORT        Pair Android 11+ wireless debugging first.
  --pair-code CODE        Six-digit wireless debugging pairing code.
  --serial SERIAL         Select an already-visible adb device.
  --apk PATH              Install this APK instead of downloading one.
  --build                 Build locally with Gradle (developer-only).
  --no-build              Accepted for compatibility; builds are already off.
  --no-launch             Do not launch the receiver after installation.
  -h, --help              Show this help.

Examples:
  scripts/install-tv.sh --wired
  scripts/install-tv.sh --wireless 192.168.1.42
  scripts/install-tv.sh --pair 192.168.1.42:37123 --pair-code 123456 \
      --wireless 192.168.1.42:5555
  scripts/install-tv.sh --apk ~/Downloads/sifi-receiver-debug.apk --wireless 192.168.1.42

Downloading requires the GitHub CLI (`gh`) or curl access to a release.
You can also download sifi-receiver-debug.apk from the Actions artifact and
pass it with --apk.
EOF
}

normalize_host_port() {
    local value="$1"
    if [[ "$value" == *:* ]]; then
        printf '%s' "$value"
    else
        printf '%s:5555' "$value"
    fi
}

download_receiver_apk() {
    local out_dir="${TMPDIR:-/tmp}/sifi-receiver-apk"
    mkdir -p "$out_dir"

    if command -v gh >/dev/null 2>&1; then
        local run_id
        run_id="$(gh run list --repo "$REPO" --workflow build-apks.yml \
            --status success --limit 1 --json databaseId \
            --jq '.[0].databaseId' 2>/dev/null || true)"
        if [[ -n "$run_id" && "$run_id" != "null" ]]; then
            echo "Downloading receiver APK from Actions run $run_id…" >&2
            rm -f "$out_dir/sifi-receiver-debug.apk"
            if gh run download "$run_id" --repo "$REPO" \
                --name "$ARTIFACT_NAME" --dir "$out_dir" >/dev/null 2>&1; then
                local downloaded
                downloaded="$(find "$out_dir" -type f -name 'sifi-receiver-debug.apk' \
                    -print -quit)"
                if [[ -n "$downloaded" ]]; then
                    printf '%s\n' "$downloaded"
                    return 0
                fi
            fi
        fi
    fi

    local release_url="https://github.com/$REPO/releases/latest/download/sifi-receiver-debug.apk"
    if command -v curl >/dev/null 2>&1; then
        echo "Downloading receiver APK from the latest GitHub release…" >&2
        local release_apk="$out_dir/sifi-receiver-debug.apk"
        if curl -fL --retry 2 --connect-timeout 15 \
            -o "$release_apk" "$release_url" >/dev/null 2>&1; then
            printf '%s\n' "$release_apk"
            return 0
        fi
    fi

    return 1
}

require_device() {
    local serial="$1"
    local deadline=$((SECONDS + 10))
    while (( SECONDS < deadline )); do
        local state
        state="$("$ADB" -s "$serial" get-state 2>/dev/null || true)"
        if [[ "$state" == "device" ]]; then
            return 0
        fi
        sleep 1
    done
    echo "adb device $serial is not ready (state: ${state:-unknown})." >&2
    echo "Accept the USB debugging prompt on the TV, or re-check --wireless." >&2
    exit 1
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --wired)
            MODE="wired"
            ;;
        --wireless)
            [[ $# -ge 2 ]] || { echo "Missing HOST[:PORT] after --wireless" >&2; exit 2; }
            MODE="wireless"
            WIRELESS="$(normalize_host_port "$2")"
            shift
            ;;
        --pair)
            [[ $# -ge 2 ]] || { echo "Missing HOST:PORT after --pair" >&2; exit 2; }
            PAIR_ADDRESS="$2"
            shift
            ;;
        --pair-code)
            [[ $# -ge 2 ]] || { echo "Missing code after --pair-code" >&2; exit 2; }
            PAIR_CODE="$2"
            shift
            ;;
        --serial)
            [[ $# -ge 2 ]] || { echo "Missing serial after --serial" >&2; exit 2; }
            SERIAL="$2"
            shift
            ;;
        --apk)
            [[ $# -ge 2 ]] || { echo "Missing path after --apk" >&2; exit 2; }
            APK="$2"
            shift
            ;;
        --build)
            BUILD=1
            ;;
        --no-build)
            BUILD=0
            ;;
        --no-launch)
            LAUNCH=0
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
    if [[ -z "$PAIR_CODE" ]]; then
        echo "Wireless pairing also needs --pair-code." >&2
        exit 2
    fi
    if [[ "$PAIR_ADDRESS" != *:* ]]; then
        echo "--pair needs the pairing HOST:PORT shown by the TV." >&2
        exit 2
    fi
    echo "Pairing with $PAIR_ADDRESS…"
    "$ADB" pair "$PAIR_ADDRESS" "$PAIR_CODE"
fi

if [[ -n "$WIRELESS" ]]; then
    echo "Connecting to $WIRELESS…"
    "$ADB" connect "$WIRELESS"
fi

ADB_TARGET=()
if [[ "$MODE" == "wired" ]]; then
    if ! "$ADB" devices | awk 'NR > 1 && $2 == "device" { found = 1 } END { exit !found }'; then
        echo "No ready USB device found." >&2
        echo "Enable USB debugging on the TV and accept the prompt." >&2
        exit 1
    fi
    ADB_TARGET=(-d)
elif [[ -n "$SERIAL" ]]; then
    require_device "$SERIAL"
    ADB_TARGET=(-s "$SERIAL")
elif [[ -n "$WIRELESS" ]]; then
    require_device "$WIRELESS"
    ADB_TARGET=(-s "$WIRELESS")
else
    mapfile -t DEVICES < <("$ADB" devices | awk 'NR > 1 && $2 == "device" { print $1 }')
    if [[ ${#DEVICES[@]} -eq 0 ]]; then
        echo "No adb device found." >&2
        echo "Connect USB and enable USB debugging, or use --wireless/--pair." >&2
        exit 1
    fi
    if [[ ${#DEVICES[@]} -gt 1 ]]; then
        echo "More than one adb device is connected:" >&2
        printf '  %s\n' "${DEVICES[@]}" >&2
        echo "Choose one with --serial SERIAL (or use --wired)." >&2
        exit 1
    fi
    ADB_TARGET=(-s "${DEVICES[0]}")
fi

if [[ $BUILD -eq 1 ]]; then
    APK="$ROOT_DIR/receiver/build/outputs/apk/debug/receiver-debug.apk"
    if [[ -x "$ROOT_DIR/gradlew" ]]; then
        echo "Building receiver debug APK locally (explicit --build)…"
        (cd "$ROOT_DIR" && ./gradlew :receiver:assembleDebug)
    elif command -v gradle >/dev/null 2>&1; then
        echo "Building receiver debug APK locally (explicit --build)…"
        (cd "$ROOT_DIR" && gradle :receiver:assembleDebug)
    else
        echo "No Gradle wrapper or gradle command found." >&2
        echo "Omit --build to download the Actions APK instead." >&2
        exit 1
    fi
elif [[ -z "$APK" ]]; then
    if ! APK="$(download_receiver_apk)"; then
        echo "Could not download the receiver APK." >&2
        echo "Download sifi-receiver-debug.apk from the Actions artifact and pass it with --apk PATH." >&2
        exit 1
    fi
fi

if [[ ! -f "$APK" ]]; then
    echo "APK not found: $APK" >&2
    echo "Download it from the GitHub Actions artifact, then pass --apk PATH." >&2
    exit 1
fi

echo "Installing $APK…"
"$ADB" "${ADB_TARGET[@]}" install -r -d "$APK"

# Runtime permissions. These can fail on older Android versions or on devices
# that do not use runtime permissions; the app still handles the fallback.
"$ADB" "${ADB_TARGET[@]}" shell pm grant "$PACKAGE" \
    android.permission.NEARBY_WIFI_DEVICES >/dev/null 2>&1 || true
"$ADB" "${ADB_TARGET[@]}" shell pm grant "$PACKAGE" \
    android.permission.ACCESS_FINE_LOCATION >/dev/null 2>&1 || true
"$ADB" "${ADB_TARGET[@]}" shell pm grant "$PACKAGE" \
    android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true

if [[ $LAUNCH -eq 1 ]]; then
    echo "Launching Sifi Receiver…"
    "$ADB" "${ADB_TARGET[@]}" shell am start \
        -n "$PACKAGE/.ReceiverActivity" >/dev/null
fi

cat <<'EOF'

Sifi Receiver installed.
On the TV:
  1. Open Sifi Receiver. It scans automatically and connects to the Sifi phone.
  2. Tap "Find Sifi phone" to retry, or pick the phone from the peer list.
On the phone:
  3. Start the repeater group if it is stopped, then tap "Start screen cast".

Wireless debugging note: on Android 11+ enable Settings > Developer options >
Wireless debugging, then use --pair/--pair-code and --wireless. The pairing port
is different from the adb connection port shown by the TV.
EOF
