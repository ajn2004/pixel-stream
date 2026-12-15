#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ROKU_DEV_TARGET="${ROKU_DEV_TARGET:-}"
ROKU_DEV_PASSWORD="${ROKU_DEV_PASSWORD:-}"
FALLBACK="${PIXELSTREAM_FALLBACK_URL:-}"

if [[ -z "$ROKU_DEV_TARGET" ]]; then
  echo "Set ROKU_DEV_TARGET to the Roku IPv4 address." >&2
  exit 2
fi
if [[ -z "$ROKU_DEV_PASSWORD" ]]; then
  read -rsp "Roku developer-mode password: " ROKU_DEV_PASSWORD
  echo
fi
if [[ "$FALLBACK" && ${#FALLBACK} -gt 2048 ]]; then
  echo "PIXELSTREAM_FALLBACK_URL exceeds 2048 characters." >&2
  exit 2
fi
if [[ "$FALLBACK" && ! "$FALLBACK" =~ ^https?://[^/@[:space:]]+(/[^[:space:]]*)?$ ]]; then
  echo "Fallback must be an HTTP(S) URL without credentials or whitespace." >&2
  exit 2
fi

command -v zip >/dev/null || { echo "zip is required" >&2; exit 2; }
command -v curl >/dev/null || { echo "curl is required" >&2; exit 2; }
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"; unset ROKU_DEV_PASSWORD' EXIT
cp -R "$ROOT/roku/." "$TMP/"
# Inject fallback as a BrightScript string literal; escape quotes and backslashes.
python3 - "$TMP/components/MainScene.brs" "$FALLBACK" <<'PY'
import json, pathlib, sys
path = pathlib.Path(sys.argv[1])
text = path.read_text()
text = text.replace('fallback = ""', 'fallback = ' + json.dumps(sys.argv[2]))
path.write_text(text)
PY
(cd "$TMP" && zip -qr "$TMP/pixelstream.zip" .)
echo "Uploading receiver package to $ROKU_DEV_TARGET ..."
if ! RESPONSE="$(curl --digest --user "rokudev:${ROKU_DEV_PASSWORD}" \
  --silent --show-error --connect-timeout 5 \
  -F "mysubmit=Install" -F "archive=@${TMP}/pixelstream.zip" \
  -w $'\n__HTTP_STATUS__:%{http_code}' \
  "http://${ROKU_DEV_TARGET}/plugin_install")"; then
  echo "Upload failed: could not reach/authenticate to the Roku installer. Check the IP, LAN, developer mode, and password." >&2
  exit 1
fi
HTTP_STATUS="${RESPONSE##*__HTTP_STATUS__:}"
BODY="${RESPONSE%$'\n'__HTTP_STATUS__:*}"
if [[ ! "$HTTP_STATUS" =~ ^2[0-9][0-9]$ ]]; then
  echo "Roku installer returned HTTP $HTTP_STATUS." >&2
  exit 1
fi
if [[ "$BODY" != *"Install Success"* && "$BODY" != *"Identical to previous version"* ]]; then
  echo "Installer returned HTTP $HTTP_STATUS but did not confirm installation." >&2
  echo "Installer response: ${BODY:0:1200}" >&2
  exit 1
fi
echo "Roku installer confirmed success (HTTP $HTTP_STATUS)."
