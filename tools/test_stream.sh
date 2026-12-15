#!/usr/bin/env bash
set -euo pipefail

command -v ffmpeg >/dev/null || { echo "ffmpeg is required" >&2; exit 2; }
command -v python3 >/dev/null || { echo "python3 is required" >&2; exit 2; }
DURATION="${PIXELSTREAM_DURATION:-300}"
PORT="${PIXELSTREAM_PORT:-8765}"
if ! [[ "$DURATION" =~ ^[1-9][0-9]*$ ]] || (( DURATION > 3600 )); then
  echo "PIXELSTREAM_DURATION must be 1..3600 seconds." >&2; exit 2
fi
if ! [[ "$PORT" =~ ^[0-9]+$ ]] || (( PORT < 1024 || PORT > 65535 )); then
  echo "PIXELSTREAM_PORT must be 1024..65535." >&2; exit 2
fi

OUT="$(mktemp -d)"
cleanup() {
  if [[ -n "${SERVER_PID:-}" ]]; then kill "$SERVER_PID" 2>/dev/null || true; fi
  rm -rf "$OUT"
}
trap cleanup EXIT INT TERM

FILTER="drawtext=text='%{localtime}':x=40:y=40:fontsize=36:fontcolor=white:box=1:boxcolor=black@0.7"
if ! ffmpeg -hide_banner -loglevel error -f lavfi \
  -i "testsrc2=size=1280x720:rate=30" -vf "$FILTER" -t "$DURATION" \
  -an -c:v libx264 -preset ultrafast -tune zerolatency -pix_fmt yuv420p \
  -g 60 -sc_threshold 0 -f hls -hls_time 2 -hls_list_size 8 \
  -hls_flags delete_segments+independent_segments "$OUT/stream.m3u8"; then
  echo "FFmpeg generation failed (check libx264/drawtext support)." >&2
  exit 1
fi

python3 -m http.server "$PORT" --bind 0.0.0.0 --directory "$OUT" \
  >"$OUT/http.log" 2>&1 &
SERVER_PID=$!
sleep 0.5
HOST_IP="$(python3 - <<'PY'
import socket
s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
try:
    s.connect(("192.0.2.1", 9))
    print(s.getsockname()[0])
finally:
    s.close()
PY
)"
URL="http://${HOST_IP}:${PORT}/stream.m3u8"
echo "HLS test stream (keep this process running): $URL"
echo "Timestamp overlay uses the workstation's local wall clock."
echo "Press Ctrl-C to stop; configured duration is ${DURATION}s."
wait "$SERVER_PID"
