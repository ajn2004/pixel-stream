# PixelStream

PixelStream is a lightweight, local-network-only project to mirror a Google
Pixel screen to a Roku. This repository currently contains **Milestone 0 only**:
a Linux workstation proof of concept for Roku discovery, receiver sideloading,
and HLS playback. There is no Android app yet.

## Milestone 0 setup

Requirements: Linux, Python 3, `zip`, `curl`, and FFmpeg (with `libx264` and
HLS support); a Roku on the same LAN with developer mode enabled for sideloading.

1. Discover Roku devices: `python3 tools/discover.py --timeout 3`
2. Set `ROKU_DEV_TARGET` to the Roku IP and `ROKU_DEV_PASSWORD` to the
   developer-mode password. Run `tools/deploy_roku.sh`. The script prompts for
   the password if not supplied; avoid putting credentials in shell history.
3. Run `tools/test_stream.sh`. It starts a bounded-duration local HTTP server
   and prints the HLS URL. Launch PixelStream on the Roku and enter that URL if
   no launch URL is supplied.

The deployment script packages and uploads the app using the Roku developer
installer. Roku's documented DIAL behavior does not establish that a custom
sideloaded app is DIAL-launchable or that DIAL transfers arbitrary app launch
parameters. That remains an open question and is not used here.

See [architecture](docs/architecture.md), [protocol notes](docs/protocol.md),
and the [manual integration checklist](docs/architecture.md#manual-integration-checklist).

## Test status

Run parser tests with `python3 -m unittest discover -s tests -v`. Discovery
requires a multicast-capable LAN; sideloading and video playback require a real
Roku. No physical Roku is presumed available or tested in this repository.
