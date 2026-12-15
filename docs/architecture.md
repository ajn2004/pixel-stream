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

Experimental framebuffer mode uses FFmpeg JPEG image2pipe output, retaining
only the latest complete JPEG in memory, and an HTTP `GET /frame.jpg` endpoint.
The Roku receiver uses two Poster nodes, loading the hidden one and swapping
only after decode success. Sequence query parameters defeat intermediary image
caches; each image request is serialized. Select it with `mode=framebuffer` and
a `/frame.jpg` URL. If mode is absent, `/frame.jpg` selects framebuffer and
other paths select HLS. HLS remains the default route.

Milestone 0 tests receiver playback from a workstation-generated H.264 HLS
stream. It does not implement phone capture, Android foreground services, Roku
control/session authentication, or end-to-end screen mirroring.

The stream URL is accepted only as an HTTP(S) URL with a hostname and no
embedded credentials; launch parameters are length bounded. The optional
`PIXELSTREAM_FALLBACK_URL` is a build-time manual fallback. Do not point the
receiver at an untrusted network.

Custom launch parameters `url` and `streamUrl`, plus Roku deep-link parameters
`contentId` and `mediaType`, are supported. `contentId` must identify an HTTP(S)
stream URL. Invalid input is reported on screen without logging its URL.
Development diagnostics are enabled only with `dev=true`; argument values are
redacted. `supports_input_launch=1` enables warm input-launch events.

Cold launch (stop the app first; replace the sample IPs):

```sh
curl -i -X POST \
  'http://192.168.1.50:8060/launch/dev?contentId=http%3A%2F%2F192.168.1.20%3A8766%2Fframe.jpg&mediaType=video&mode=framebuffer&dev=true'
```

Warm launch (leave the app running; input-launch event):

```sh
curl -i -X POST \
  'http://192.168.1.50:8060/launch/dev?contentId=http%3A%2F%2F192.168.1.20%3A8766%2Fframe.jpg&mediaType=video&mode=framebuffer&dev=true'
```

For HLS, pass `contentId=http%3A%2F%2F192.168.1.20%3A8765%2Fstream.m3u8`
and `mode=hls`. HTTP 200 alone does not prove the app consumed the launch
request; verify the Roku display. ECP is only a development test mechanism.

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

## Framebuffer manual hardware benchmark

1. Start `python3 tools/test_framebuffer.py`; permit inbound TCP 8766 on the
   workstation's private LAN interface.
2. Sideload with the framebuffer URL as `PIXELSTREAM_FALLBACK_URL`, then launch
   with `mode=framebuffer` (the development Roku's tested remote launch method
   may be used; do not treat ECP as production mobile launch).
3. Test 1280x720 at 15 FPS first, then 1920x1080 at 15 FPS. Record actual
   resolution/FPS options, displayed FPS from the receiver, latency measured
   from the burned-in timestamp using synchronized video, and stability over
   at least five minutes. Interrupt/recover LAN and press Back/Home.
4. Record Roku model/software, workstation/FFmpeg version, Wi-Fi conditions,
   median and p95 latency, displayed FPS, and any stalls or memory warnings.
   Repeat the HLS test separately as a baseline.

Performance targets (not verified): below 500 ms end-to-end latency and at
least 15 effective FPS. Existing hardware results apply only to HLS: about
6–7 seconds minimum with 1-second segments and playlist size 3. Framebuffer
latency, sustained frame rate, and texture-memory behavior have not yet been
measured on Roku hardware. The receiver's memory display is an estimate for two
1920x1080 RGBA textures, not an OS-reported allocation.

## Unsupported / assumptions requiring hardware

- DIAL launchability of an arbitrary sideloaded app, launch parameter delivery,
  and any `dial_title` manifest behavior are not established by the cited
  official docs. No `dial_title` attribute is included.
- Roku codec/profile/level, HLS segment, audio/video combination, and playback
  performance vary by model/OS; validate on actual target devices.
- The demo is cleartext HTTP on a trusted LAN and has no session authentication.
- Roku framebuffer decoding performance, remote termination, reconnect
  semantics, and background behavior require hardware validation. Android
  capture/encoding is not implemented.
- A browser-based text entry UI for stream URLs is intentionally omitted;
  set the manual fallback and reinstall for a simple physical-device test.
- The workstation HLS integration test does not validate Roku decoding. Roku
  playback, installer success on each OS release, and DIAL behavior require
  physical-device testing.
