# Milestone 0 architecture

```text
Linux workstation
  tools/discover.py -- SSDP M-SEARCH / Roku ECP advertisement responses
  tools/deploy_roku.sh -- ZIP + developer installer upload (HTTP Digest)
  FFmpeg (-re) -> atomic HLS segments -> Python standard-library HTTP server
                                      |
                                      | local HTTP (LAN)
                                      v
Roku SceneGraph Video node <- validated stream URL
```

Milestone 0 tests receiver playback from a workstation-generated H.264 HLS
stream. It does not implement phone capture, Android foreground services, Roku
control/session authentication, or end-to-end screen mirroring.

The stream URL is accepted only as an HTTP(S) URL with a hostname and no
embedded credentials; launch parameters are length bounded. The optional
`PIXELSTREAM_FALLBACK_URL` is a build-time manual fallback. Do not point the
receiver at an untrusted network.

The test runner starts the HTTP server before FFmpeg. FFmpeg uses real-time
input pacing, a configurable `PIXELSTREAM_SEGMENT_DURATION` (default 2 seconds),
and the HLS `temp_file` flag so each completed segment is renamed into place
atomically. `PIXELSTREAM_PLAYLIST_SIZE` controls the bounded sliding window.
Both child processes are stopped and waited for on exit, Ctrl-C, or TERM.

## Latency measurement

`tools/test_stream.sh` draws the source wall-clock time with FFmpeg
`drawtext`. Keep the workstation and a camera used to film the
Roku display synchronized to the same clock (or use a high-frame-rate camera
showing both the source clock and Roku screen). Record several visible
timestamps and calculate display time minus burned-in source time. Report
median and 95th percentile, sample count, stream frame rate, and network
conditions. This measures encode + HLS segmenting/buffering + network + Roku
decode/display; it is not a phone screen-capture latency measurement.

## Manual integration checklist

- [ ] Enable Roku developer mode and note its IP address.
- [ ] Run discovery; confirm the response identifies the same Roku.
- [ ] Start the test stream, configure its printed URL as
  `PIXELSTREAM_FALLBACK_URL`, and sideload with `ROKU_DEV_TARGET`.
- [ ] Confirm installer success text, then launch PixelStream from the Roku tile
  with the physical remote. The receiver has no URL-entry interface.
- [ ] Confirm timestamp moves, video continues for at least one minute, and
  network interruption/recovery behavior is recorded.
- [ ] Press Back/Home and document whether Roku exits playback as expected.
- [ ] Measure latency with the method above; record Roku model/OS and FFmpeg
  version.

## Unsupported / assumptions requiring hardware

- DIAL launchability of an arbitrary sideloaded app, launch parameter delivery,
  and any `dial_title` manifest behavior are not established by the cited
  official docs. No `dial_title` attribute is included.
- Roku codec/profile/level, HLS segment, audio/video combination, and playback
  performance vary by model/OS; validate on actual target devices.
- The demo is cleartext HTTP on a trusted LAN and has no session authentication.
- Roku remote termination, reconnect semantics, background behavior, Android
  capture/encoding, and low-latency tuning are not implemented.
- A browser-based text entry UI for stream URLs is intentionally omitted;
  set the manual fallback and reinstall for a simple physical-device test.
- The workstation HLS integration test does not validate Roku decoding. Roku
  playback, installer success on each OS release, and DIAL behavior require
  physical-device testing.
