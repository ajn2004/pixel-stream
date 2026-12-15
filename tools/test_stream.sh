#!/usr/bin/env bash
set -euo pipefail

command -v ffmpeg >/dev/null || { echo "ffmpeg is required" >&2; exit 2; }
command -v python3 >/dev/null || { echo "python3 is required" >&2; exit 2; }
DURATION="${PIXELSTREAM_DURATION:-300}"
PORT="${PIXELSTREAM_PORT:-8765}"
SEGMENT_DURATION="${PIXELSTREAM_SEGMENT_DURATION:-2}"
PLAYLIST_SIZE="${PIXELSTREAM_PLAYLIST_SIZE:-8}"
if ! [[ "$DURATION" =~ ^[1-9][0-9]*$ ]] || (( DURATION > 3600 )); then
  echo "PIXELSTREAM_DURATION must be 1..3600 seconds." >&2; exit 2
fi
if ! [[ "$PORT" =~ ^[0-9]+$ ]] || (( PORT < 1024 || PORT > 65535 )); then
  echo "PIXELSTREAM_PORT must be 1024..65535." >&2; exit 2
fi
if ! [[ "$SEGMENT_DURATION" =~ ^[1-9][0-9]*$ ]] || (( SEGMENT_DURATION > 10 )); then
  echo "PIXELSTREAM_SEGMENT_DURATION must be 1..10 seconds." >&2; exit 2
fi
if ! [[ "$PLAYLIST_SIZE" =~ ^[1-9][0-9]*$ ]] || (( PLAYLIST_SIZE > 60 )); then
  echo "PIXELSTREAM_PLAYLIST_SIZE must be 1..60." >&2; exit 2
fi

OUT="$(mktemp -d)"
SERVER_PID=""
FFMPEG_PID=""
cleanup() {
  trap - EXIT INT TERM
  for pid in "$FFMPEG_PID" "$SERVER_PID"; do
    if [[ -n "$pid" ]] && kill -0 "$pid" 2>/dev/null; then
      kill "$pid" 2>/dev/null || true
    fi
  done
  for pid in "$FFMPEG_PID" "$SERVER_PID"; do
    if [[ -n "$pid" ]]; then wait "$pid" 2>/dev/null || true; fi
  done
  rm -rf "$OUT"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

FILTER="drawtext=text='%{localtime}':x=40:y=40:fontsize=36:fontcolor=white:box=1:boxcolor=black@0.7"
python3 -m http.server "$PORT" --bind 0.0.0.0 --directory "$OUT" \
  >"$OUT/http.log" 2>&1 &
SERVER_PID=$!
sleep 0.3
if ! kill -0 "$SERVER_PID" 2>/dev/null; then
  echo "HTTP server failed to start; inspect Python/network diagnostics." >&2
  cat "$OUT/http.log" >&2
  exit 1
fi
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
echo "Segment duration: ${SEGMENT_DURATION}s; clip duration: ${DURATION}s."
echo "On Roku, choose the PixelStream tile; use PIXELSTREAM_FALLBACK_URL at packaging time."

# -re paces the lavfi source at its declared frame rate; temp_file makes HLS
# segment publication an atomic rename after the segment is complete.
ffmpeg -hide_banner -loglevel warning -re -f lavfi \
  -i "testsrc2=size=1280x720:rate=30" -vf "$FILTER" -t "$DURATION" \
  -an -c:v libx264 -preset ultrafast -tune zerolatency -pix_fmt yuv420p \
  -g "$((SEGMENT_DURATION * 30))" -sc_threshold 0 -f hls \
  -hls_time "$SEGMENT_DURATION" -hls_list_size "$PLAYLIST_SIZE" \
  -hls_flags delete_segments+independent_segments+temp_file \
  "$OUT/stream.m3u8" &
FFMPEG_PID=$!
if ! wait "$FFMPEG_PID"; then
  echo "FFmpeg exited unsuccessfully; check the encoder/filter diagnostics above." >&2
  exit 1
fi
FFMPEG_PID=""
echo "Test clip finished; stopping HTTP server."
