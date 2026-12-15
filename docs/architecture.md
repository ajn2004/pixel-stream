# Milestone 0 architecture

```text
Linux workstation
  tools/discover.py -- SSDP M-SEARCH / Roku ECP advertisement responses
  tools/deploy_roku.sh -- ZIP + developer installer upload
  FFmpeg -> HLS files -> Python standard-library HTTP server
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
- [ ] Set `ROKU_DEV_TARGET` and `ROKU_DEV_PASSWORD`; sideload the ZIP.
- [ ] Start the test stream and note the printed URL; keep the server running.
- [ ] Launch the receiver from the Roku tile. Enter the URL using the fallback
  configured at packaging time, or verify the launch-parameter path on hardware.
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
