# PixelStream architecture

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

The workstation framebuffer harness uses FFmpeg JPEG image2pipe output, retaining
only the latest complete JPEG in memory, and an HTTP `GET /frame.jpg` endpoint.
The Roku receiver uses two Poster nodes, loading the hidden one and swapping
only after decode success. Sequence query parameters defeat intermediary image
caches; each image request is serialized. Select it with `mode=framebuffer` and
a `/frame.jpg` URL. If mode is absent, `/frame.jpg` selects framebuffer and
other paths select HLS. HLS remains the default route.

Milestone 1 Android sender runs a MediaProjection foreground service, VirtualDisplay
and ImageReader. Capture dimensions fit within 1920x1080 in either orientation.
Frames are cropped for row/pixel stride, then encoded as JPEG on a worker thread.
The app exposes 720p/1080p profiles, 15/20/30 FPS targets, and JPEG quality.
The default target is 15 FPS and quality 80; 30 FPS is experimental.
A per-frame throttle acquires and closes discarded Images before copying pixels. A
single replaceable latest-frame slot feeds an embedded HTTP server on TCP 8766;
no history, disk writes, or external service is involved. Each session has a
random token required as `?token=...`; sequence cache-buster parameters remain
accepted. The app displays the session URL for manual use with the existing Roku
development launch command; automatic Roku launch is out of scope. Persistent
notifications omit the ephemeral token-bearing URL. Roku system-generated texture
warnings may still include the full Poster URI and session token; application
logging redacts it, but the receiver cannot redact platform-generated warnings.

The listener uses the active Wi-Fi link address and capture stops on projection
revocation, network loss, notification/app Stop, or receiver inactivity after
an initial connection grace period. Orientation changes reconfigure the
existing VirtualDisplay, not a second display for the same projection token.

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

Validated hardware: Roku framebuffer playback from workstation JPEG at
1280x720/15 FPS showed approximately 500 ms latency; HLS showed approximately
6–7 seconds. Android capture/encoding and end-to-end performance require fresh
physical-device testing. Record encode time, served FPS and approximate
bandwidth during that test. The receiver's memory display is an estimate for two
1920x1080 RGBA textures, not an OS-reported allocation.

## Unsupported / assumptions requiring hardware

- DIAL launchability of an arbitrary sideloaded app, launch parameter delivery,
  and any `dial_title` manifest behavior are not established by the cited
  official docs. No `dial_title` attribute is included.
- Roku codec/profile/level, HLS segment, audio/video combination, and playback
  performance vary by model/OS; validate on actual target devices.
- M2 display fit uses Roku's reported display size and SceneGraph `scaleToFit`
  against the full screen bounds. Android API 34+ captured-content resize events
  resize the existing reader/display; older versions retain orientation-based
  resizing. Repeated physical rotation and device-specific scaling still require
  hardware validation.
- The demo is cleartext HTTP on a trusted LAN. Android requests require a
  random session token; this is not encryption or LAN-wide access control.
- Android capture/encoding, receiver-driven stop timing and network behavior
  require physical-device validation.
- A browser-based text entry UI for stream URLs is intentionally omitted;
  set the manual fallback and reinstall for a simple physical-device test.
- The workstation HLS integration test does not validate Roku decoding. Roku
  playback, installer success on each OS release, and DIAL behavior require
  physical-device testing.

## Milestone 1 validation status

Automated repository results: workstation Python tests and Roku static syntax
validation are the reproducible checks for this milestone. Android JVM tests are
provided for latest-frame replacement, HTTP headers/authentication, and idle
lifecycle timing, but require a working Android SDK/JDK build environment.
Physical Android capture, encode timing, served FPS/bandwidth and end-to-end
latency have not been measured as part of this change. Previously reported Roku
framebuffer figures used the workstation-generated source, not this Android app.
Texture-cache growth during sustained Roku streaming remains unmeasured.

## M1.2 launch and performance checks

`tools/test_android_to_roku.py --cold-launch` waits for a fresh Android session,
validates advancing authenticated JPEG responses, then uses the workstation's
known-good Roku development `POST /launch/dev` request. Use
`--existing-session` to reuse the currently active Android URL and exercise a
warm Roku launch. These are workstation ECP/development tests, not production
mobile launch mechanisms. `perf=true` enables the Roku request-to-Poster-ready
overlay; `verboseLogs=true` independently enables per-request logging.

Android's on-screen rates are rolling five-second interval estimates; copy and
JPEG median/p95 are calculated over a bounded recent sample window. Roku's
overlay reports request-to-ready timings and observed successful Poster loads.
These automated measurements do not establish 30 unique displayed FPS, sub-500ms
latency, or ten-minute memory stability. Those require continuous screen motion
and physical Android/Roku testing across 720p and 1080p. The current receiver
continues to serialize its double-buffered Poster requests; a concurrent
three-Poster experiment has not been validated or enabled.

## M3 audio feasibility gate

No Roku hardware/session was available for the requested SceneGraph `Audio`
proof of concept. Continuous-format compatibility, startup/steady-state latency,
buffering under simultaneous JPEG rendering, and A/V synchronization therefore
have **not been measured**. Audio transport is intentionally not implemented:
without those measurements there is no validated transport against which to
design Android AAC/PCM capture, buffering, authentication, or synchronization.

Before implementation, exercise continuous audio candidates from a desktop
LAN sender through a SceneGraph `Audio` node while the existing double-buffered
JPEG renderer is active. For each supported format record Roku model/OS,
container/codec/sample rate/channels, startup latency, steady-state audio delay,
underruns, and buffer/latency trend over at least five minutes. Then measure
simultaneous flash + audible pulse A/V offset with a high-frame-rate camera;
repeat video-only and audio-plus-video. Do not change the framebuffer video
architecture unless these results show Roku audio buffering cannot meet the
100 ms synchronization target.
