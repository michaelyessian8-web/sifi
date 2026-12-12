#!/usr/bin/env bash
set -euo pipefail

# Downloads both Sifi APKs from GitHub Actions and copies them into the
# emulated Downloads folder so they can be installed or sent to the TV with
# any file manager. No APK is built locally and no installer is opened.

REPO="${SIFI_REPO:-michaelyessian8-web/sifi}"
ARTIFACT_NAME="sifi-debug-apks"
PHONE_APK_NAME="sifi-repeater-debug.apk"
TV_APK_NAME="sifi-receiver-debug.apk"

RUN_ID=""
DEST=""

usage() {
    cat <<'EOF'
Download both Sifi APKs and extract them into emulated Downloads.

No local Gradle build is used. The script only downloads and copies files; it
does not install anything or open a share sheet.

Usage:
  scripts/prepare-apks.sh [options]

Options:
  --run ID    Download a specific "Build APKs" Actions run.
  --dir DIR   Copy the APKs into DIR instead of Downloads.
  -h, --help  Show this help.

Defaults:
  - APKs come from the latest successful "Build APKs" run, then the latest
    GitHub release.
  - Destination is ~/storage/downloads (Termux shared Downloads), then
    /sdcard/Download, then ~/Downloads.
  - Output files:
      sifi-repeater-debug.apk  (phone app)
      sifi-receiver-debug.apk  (TV app)

Examples:
  scripts/prepare-apks.sh
  scripts/prepare-apks.sh --dir ~/Downloads
  scripts/prepare-apks.sh --run 49012622687

Set SIFI_REPO=owner/repo to use a fork.
EOF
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
            DEST="$2"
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

if [[ -z "$DEST" ]]; then
    for candidate in "$HOME/storage/downloads" "/sdcard/Download" "/storage/emulated/0/Download"; do
        if [[ -d "$candidate" && -w "$candidate" ]]; then
            DEST="$candidate"
            break
        fi
    done
    [[ -n "$DEST" ]] || DEST="$HOME/Downloads"
fi

if ! mkdir -p "$DEST" 2>/dev/null || [[ ! -w "$DEST" ]]; then
    echo "Cannot write to $DEST" >&2
    echo "On Termux run 'termux-setup-storage' and approve the prompt, then retry." >&2
    exit 1
fi
DEST="$(cd "$DEST" && pwd)"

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
            echo "Actions artifact, then copy the two APK files manually." >&2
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

cp -f "$PHONE_APK" "$DEST/$PHONE_APK_NAME"
cp -f "$TV_APK" "$DEST/$TV_APK_NAME"

chmod 644 "$DEST/$PHONE_APK_NAME" "$DEST/$TV_APK_NAME" 2>/dev/null || true

cat <<EOF

Copied both APKs to:
  $DEST/$PHONE_APK_NAME
  $DEST/$TV_APK_NAME

Install the phone app:
  1. Open Downloads (or any file manager) and tap sifi-repeater-debug.apk.
  2. Allow "Install unknown apps" for the file manager when prompted.

Install the TV app:
  1. Pair the TV with this phone in Bluetooth settings.
  2. Share sifi-receiver-debug.apk from Downloads with Bluetooth and choose
     the TV. (The Sifi phone app's "Share receiver APK" button also works.)
  3. Accept the file on the TV, open Downloads there, tap the APK, and allow
     "Install unknown apps" for the TV file manager.

No cable, Bluetooth, or adb? Open the Downloader app on the TV and enter:
  https://michaelyessian8-web.github.io/sifi/
Or use the direct link:
  https://github.com/michaelyessian8-web/sifi/releases/latest/download/sifi-receiver-debug.apk

If the files are not visible in Downloads, run 'termux-setup-storage' once
and retry.
EOF
