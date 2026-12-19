# PixelStream

PixelStream is a lightweight, local-network-only project to mirror a Google
Pixel screen to a Roku. This repository currently contains **Milestone 0 only**:
a Linux workstation proof of concept for Roku discovery, receiver sideloading,
HLS playback, and experimental JPEG framebuffer playback, plus a native Android
sender for screen capture and JPEG framebuffer streaming.

## Milestone 0 setup

Requirements: Linux, Python 3, `zip`, `curl`, and FFmpeg with `libx264`, HLS,
and `drawtext`; a physical Roku on the same LAN with developer mode enabled.

### Physical-device test (two terminals)

1. On the Roku, enable **Settings > System > Advanced system settings >
   Developer options** (developer mode), set its password, and note its LAN IP.
   The Roku and workstation must be on the same non-client-isolated network.
2. On the workstation, run `python3 tools/discover.py --timeout 3`. Confirm the
   discovered location/IP matches the Roku. If not, check multicast routing,
   firewall, and Wi-Fi client isolation.
3. In terminal A, start the live test stream:
   `PIXELSTREAM_DURATION=300 tools/test_stream.sh`.
   Copy its printed `http://<workstation-LAN-IP>:8765/stream.m3u8` URL. Keep
   this command running. For firewall guidance, permit inbound TCP 8765 on the
   workstation's private LAN interface.
4. In terminal B, install the receiver with that stream URL configured as its
   manual fallback:
   ```sh
   export ROKU_DEV_TARGET=192.168.1.50   # replace with discovered Roku IP
   export PIXELSTREAM_FALLBACK_URL=http://192.168.1.20:8765/stream.m3u8
   tools/deploy_roku.sh
   ```
   The script prompts for the developer password and verifies the installer's
   response contains a success message. The fallback URL is compiled into this
   test package. **The receiver has no URL-entry interface.**
5. On the Roku, use the physical remote to select the PixelStream tile if it
   did not launch after installation. Confirm the timestamped picture moves.
   Press Back/Home to stop/leave playback. In terminal A, Ctrl-C stops both
   FFmpeg and the HTTP server.
6. Record Roku model/software version, workstation OS, network topology, and
   observed playback/latency. For latency measurement, follow
   [the measurement method](docs/architecture.md#latency-measurement).

To investigate DIAL separately, run
`python3 tools/probe_dial.py --app PixelStream` to inspect DIAL app discovery
and app-resource lookup. `--launch` makes an explicit **bare** DIAL launch
attempt with no launch URL. It is an experimental probe, not a production
mobile mechanism; the result is device/app-specific.

For development-only ECP testing, replace the sample IPs below. The URL in
`contentId` is percent-encoded. Cold launch (stop the app first):

```sh
ROKU_IP=192.168.1.50
curl -i -X POST \
  "http://${ROKU_IP}:8060/launch/dev?contentId=http%3A%2F%2F192.168.1.20%3A8766%2Fframe.jpg&mediaType=video&mode=framebuffer&dev=true"
```

Warm launch (leave the app running; this sends the same parameters as an input-launch event):

```sh
ROKU_IP=192.168.1.50
curl -i -X POST \
  "http://${ROKU_IP}:8060/launch/dev?contentId=http%3A%2F%2F192.168.1.20%3A8766%2Fframe.jpg&mediaType=video&mode=framebuffer&dev=true"
```

For HLS, replace the encoded contentId with
`http%3A%2F%2F192.168.1.20%3A8765%2Fstream.m3u8` and set `mode=hls` (or omit
mode; non-framebuffer paths default to HLS). A 200 response confirms only that
ECP accepted the request; check the Roku screen and development logs to confirm
launch handling.

The deployment script packages and uploads the app using the Roku developer
installer. Roku's documented DIAL behavior does not establish that a custom
sideloaded app is DIAL-launchable or that DIAL transfers arbitrary app launch
parameters. That remains an open question and is not used here.

See [architecture](docs/architecture.md), [protocol notes](docs/protocol.md),
and the [manual integration checklist](docs/architecture.md#manual-integration-checklist).

### Workstation framebuffer harness

Start `python3 tools/test_framebuffer.py` (defaults: 1280x720, 15 FPS,
port 8766) and package/install the receiver. Launch it with the launch
parameter `mode=framebuffer` and the URL
`http://<workstation-LAN-IP>:8766/frame.jpg`. Options: `--width`, `--height`,
`--quality` (FFmpeg qscale 2..31), `--fps` (1..30), and `--port`. See the
manual benchmark in the architecture document. This is an experimental path;
HLS remains available and unchanged.

## Android sender (Milestone 1)

The Android app includes asynchronous Roku SSDP discovery, a PixelStream TCP
readiness probe, remembered selection, and manual IPv4 entry. With PixelStream
already open on Roku, selecting an available receiver requests Roku approval,
then Android screen-capture permission, and starts the authenticated framebuffer
session. Cold launch remains unsupported; open PixelStream on Roku first. See
[control protocol and DIAL limitations](docs/protocol.md#pixelstream-receiver-discovery-and-m4-status).

For an autonomous session, start PixelStream on the Roku and leave its
**Ready to connect** screen visible. On Android, refresh discovery and tap the
receiver marked available. Approve **Allow Once** on the TV, then approve the
Android screen-capture prompt. The Android status should progress through
Connecting, Awaiting TV Approval, Awaiting Screen Capture Permission, Starting
Stream, and Streaming. Use Stop on either device to end the session. This path
has passed protocol unit/build/static checks only; physical end-to-end Roku and
Android validation is still required and is not claimed here.

Build with `cd android && ./gradlew assembleDebug`; install with
`adb install -r app/build/outputs/apk/debug/app-debug.apk`. Open PixelStream,
expand **Advanced developer tools**, tap **Start capture test**, approve Android
screen capture, then use the displayed session URL with the existing desktop
development launch command above. Both
devices must share a non-isolated Wi-Fi network. Treat the tokenized URL as
private and stop the session when done. Capture defaults to 1280x720 (or
720x1280), 15 FPS and JPEG quality 80. Frames are never persisted.

To validate on a phone: run `adb devices`, install/open the debug APK, start a
session and approve capture, then use the displayed URL in the workstation's
existing `mode=framebuffer` development launch command. Confirm live picture,
background operation and Stop from both notification and app; test Wi-Fi loss,
screen rotation and repeated start/stop. The app reports approximate encode
time, served FPS and bandwidth; record these with phone model/Android version,
Wi-Fi conditions and observed Roku latency.

Physical-device testing is still required for Android permission UX, sustained
performance, networking and Roku interoperability; automated tests do not
establish those behaviors.

For a workstation-assisted live check, start the utility first, then start
PixelStream on Android and approve screen capture:

```sh
python3 tools/test_android_to_roku.py --roku <ROKU_LAN_IP>
```

The utility waits over ADB for a new active session, fetches and validates
multiple JPEGs with advancing frame sequences, then sends the existing
development-only Roku launch request. It does not start Android capture; Roku
playback still needs physical-device confirmation.

The local build environment must provide JDK 17 and Android SDK platform/build
tools 35. This repository does not check in a generated APK.

## Make tasks

Run `make help` to list common tasks. `make test` runs workstation tests,
`make check` also checks Roku BrightScript syntax, and `make deploy` installs
the Roku receiver.

Copy `.env.example` to `.env` for local settings; `.env` is ignored by Git.
Set `ROKU_DEV_TARGET` and optionally `PIXELSTREAM_FALLBACK_URL` for `make
deploy`. The deployment script prompts for the Roku developer password unless
`ROKU_DEV_PASSWORD` is supplied in the environment.

For Android over Wi-Fi, enable Wireless debugging on the phone and set
`ANDROID_DEVICE` in `.env` to its ADB address including port
(for example `192.168.1.42:5555`). Pair/connect the workstation in Android's
Wireless debugging settings first if required by the device. Run
`make android-device` to build, test, connect, install, and launch; `make
android-connect` only connects/checks the ADB connection. `make android-install`
installs an already-built APK on the currently selected ADB device.

## Test status

Run all workstation tests with `python3 -m unittest discover -s tests -v`.
The HLS integration test requires FFmpeg/libx264 and a locally bindable port;
it checks that the served media sequence advances while FFmpeg and HTTP server
are running. SSDP discovery, DIAL, sideloading, and actual Roku playback require
the relevant LAN/device and are not replaced by those automated tests.
