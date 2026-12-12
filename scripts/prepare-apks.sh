#!/usr/bin/env bash
set -euo pipefail

# Downloads both Sifi APKs from GitHub Actions, installs the phone app, and
# stages the TV APK so it can be sent to the TV over Bluetooth.
#
# The APK is never built locally. Everything comes from CI.

REPO="${SIFI_REPO:-michaelyessian8-web/sifi}"
ARTIFACT_NAME="sifi-debug-apks"
PHONE_APK_NAME="sifi-repeater-debug.apk"
TV_APK_NAME="sifi-receiver-debug.apk"

RUN_ID=""
APK_DIR=""
PHONE_SERIAL="${ANDROID_SERIAL:-}"
INSTALL=1
SHARE="auto"

usage() {
    cat <<'EOF'
Download both Sifi APKs, install the phone app, and stage the TV APK for a
Bluetooth transfer. No local Gradle build is used.

Usage:
  scripts/prepare-apks.sh [options]

Options:
  --run ID             Download a specific "Build APKs" Actions run.
  --dir DIR            Save/stage the APKs in DIR.
  --phone-serial S     Install the phone APK with adb on serial S.
  --no-install         Download and stage only; do not install the phone APK.
  --share              Open the Android share sheet for the TV APK.
  --no-share           Do not open the share sheet; only print the path.
  -h, --help           Show this help.

Defaults:
  - APKs come from the latest successful "Build APKs" run, then the latest
    GitHub release.
  - On Termux the APKs are staged in shared Downloads when available, the
    phone APK is opened in the system package installer, and the TV APK is
    offered in the Android share sheet (choose Bluetooth).
  - On a computer with one adb device, the phone APK is installed with
    `adb install`. Otherwise the path and manual steps are printed.

Examples:
  scripts/prepare-apks.sh
  scripts/prepare-apks.sh --no-share
  scripts/prepare-apks.sh --phone-serial R58M1234ABC --dir ~/Downloads
  scripts/prepare-apks.sh --run 49011775837 --no-install

Set SIFI_REPO=owner/repo to use a fork.
EOF
}

is_termux() {
    [[ -n "${TERMUX_VERSION:-}" || -n "${PREFIX:-}" && "${PREFIX}" == *com.termux* ]]
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --run)
            [[ $# -ge 2 ]] || { echo "Missing run ID after --run" >&2; exit 2; }
            RUN_ID="$2"
            shift
            ;;
        --dir)
            [[ $# -ge 2 ]] || { echo "Missing directory after --dir" >&2; exit 2; }
            APK_DIR="$2"
            shift
            ;;
        --phone-serial)
            [[ $# -ge 2 ]] || { echo "Missing serial after --phone-serial" >&2; exit 2; }
            PHONE_SERIAL="$2"
            shift
            ;;
        --no-install)
            INSTALL=0
            ;;
        --share)
            SHARE=1
            ;;
        --no-share)
            SHARE=0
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

if [[ -z "$APK_DIR" ]]; then
    if is_termux; then
        for candidate in "$HOME/storage/downloads" "$HOME/storage/shared/Download"; do
            if [[ -d "$candidate" ]]; then
                APK_DIR="$candidate"
                break
            fi
        done
    fi
    [[ -n "$APK_DIR" ]] || APK_DIR="$HOME/Downloads"
fi
mkdir -p "$APK_DIR"
APK_DIR="$(cd "$APK_DIR" && pwd)"

TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/sifi-apks.XXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT

latest_run_id() {
    command -v gh >/dev/null 2>&1 || return 1
    gh run list --repo "$REPO" --workflow build-apks.yml \
        --status success --limit 1 --json databaseId \
        --jq '.[0].databaseId' 2>/dev/null
}

download_from_run() {
    local run_id="$1"
    command -v gh >/dev/null 2>&1 || return 1
    gh run download "$run_id" --repo "$REPO" \
        --name "$ARTIFACT_NAME" --dir "$TMP_DIR" >/dev/null 2>&1
}

download_from_release() {
    command -v curl >/dev/null 2>&1 || return 1
    local name
    for name in "$PHONE_APK_NAME" "$TV_APK_NAME"; do
        curl -fL --retry 2 --connect-timeout 15 \
            -o "$TMP_DIR/$name" \
            "https://github.com/$REPO/releases/latest/download/$name" \
            >/dev/null 2>&1 || return 1
    done
}

if [[ -n "$RUN_ID" ]]; then
    echo "Downloading APKs from Actions run $RUN_ID…"
    download_from_run "$RUN_ID" || {
        echo "Could not download run $RUN_ID. Check the run ID and repository." >&2
        exit 1
    }
else
    RUN_ID="$(latest_run_id || true)"
    if [[ -n "$RUN_ID" && "$RUN_ID" != "null" ]]; then
        echo "Downloading APKs from the latest successful run $RUN_ID…"
        download_from_run "$RUN_ID" || RUN_ID=""
    fi
    if [[ -z "$RUN_ID" || "$RUN_ID" == "null" ]]; then
        echo "Downloading APKs from the latest GitHub release…"
        download_from_release || {
            echo "Could not download the APKs." >&2
            echo "Install the GitHub CLI (gh) or download sifi-debug-apks from the" >&2
            echo "Actions artifact, then install the APKs manually." >&2
            exit 1
        }
    fi
fi

PHONE_APK="$(find "$TMP_DIR" -type f -name "$PHONE_APK_NAME" -print -quit)"
TV_APK="$(find "$TMP_DIR" -type f -name "$TV_APK_NAME" -print -quit)"
if [[ -z "$PHONE_APK" || -z "$TV_APK" ]]; then
    echo "The downloaded artifact did not contain both APKs:" >&2
    find "$TMP_DIR" -type f -printf '  %P\n' >&2
    exit 1
fi

cp -f "$PHONE_APK" "$APK_DIR/$PHONE_APK_NAME"
cp -f "$TV_APK" "$APK_DIR/$TV_APK_NAME"

echo
echo "Phone APK: $APK_DIR/$PHONE_APK_NAME"
echo "TV APK:    $APK_DIR/$TV_APK_NAME"

install_phone_apk() {
    local apk="$1"

    if is_termux; then
        if command -v termux-open >/dev/null 2>&1; then
            echo "Opening the phone installer (approve it on this device)…"
            termux-open --content-type application/vnd.android.package-archive "$apk"
            return 0
        fi
        return 1
    fi

    command -v adb >/dev/null 2>&1 || return 1

    local -a args=(install -r -d "$apk")
    if [[ -n "$PHONE_SERIAL" ]]; then
        args=(-s "$PHONE_SERIAL" "${args[@]}")
    else
        local -a devices
        mapfile -t devices < <(adb devices 2>/dev/null |
            awk 'NR > 1 && $2 == "device" { print $1 }')
        if [[ ${#devices[@]} -eq 1 ]]; then
            args=(-s "${devices[0]}" "${args[@]}")
        elif [[ ${#devices[@]} -eq 0 ]]; then
            return 1
        else
            echo "More than one adb device is connected; use --phone-serial." >&2
            printf '  %s\n' "${devices[@]}" >&2
            return 1
        fi
    fi

    echo "Installing the phone APK with adb…"
    adb "${args[@]}"
}

if [[ $INSTALL -eq 1 ]]; then
    if ! install_phone_apk "$APK_DIR/$PHONE_APK_NAME"; then
        echo
        echo "The phone APK was not installed automatically." >&2
        echo "Open this file on the phone and approve the installer:" >&2
        echo "  $APK_DIR/$PHONE_APK_NAME" >&2
    fi
fi

if [[ "$SHARE" == "auto" ]]; then
    if is_termux && command -v termux-share >/dev/null 2>&1; then
        SHARE=1
    else
        SHARE=0
    fi
fi

if [[ $SHARE -eq 1 ]]; then
    if command -v termux-share >/dev/null 2>&1; then
        echo
        echo "Opening the share sheet for the TV APK; choose Bluetooth."
        termux-share -a android.intent.action.SEND \
            -c application/vnd.android.package-archive \
            -t "Send Sifi Receiver to the TV" \
            "$APK_DIR/$TV_APK_NAME"
    else
        echo "termux-share was not found; share the TV APK manually." >&2
        SHARE=0
    fi
fi

if [[ $SHARE -eq 0 ]]; then
    cat <<EOF

Stage the TV APK for Bluetooth:
  1. Pair the TV with this phone in Bluetooth settings.
  2. Open the file manager / Downloads app and share
     $APK_DIR/$TV_APK_NAME
     with Bluetooth, then choose the TV.
  3. Accept the file on the TV and install it from Downloads.

On Termux, run 'termux-setup-storage' once if the file is not visible in
Downloads, or re-run this script with --share after installing termux-api.
EOF
fi

if is_termux && [[ "$APK_DIR" != *"/storage/"* ]]; then
    cat <<EOF

Note: $APK_DIR is private app storage. Run 'termux-setup-storage' so the
script can stage APKs in shared Downloads and other apps can open them.
EOF
fi
