# Discovery and launch protocol research

## SSDP discovery

Roku's [official External Control Protocol documentation](https://developer.roku.com/docs/developer-program/discovery/external-control-api.md)
documents SSDP at `239.255.255.250:1900`. Its Roku discovery request uses
`ST: roku:ecp`; responses include a `Location` URL (typically port 8060) and
`USN`. `tools/discover.py` uses this request and parses HTTP-style headers
case-insensitively. SSDP responses are unauthenticated network announcements;
the script only reports the advertised endpoint and does not issue controls.

## DIAL and `dial_title`

Roku's official ECP documentation says the platform supports DIAL, and describes
the first-screen app as a **DIAL-aware app installed on the device**. Its
documented DIAL discussion links to the DIAL protocol and Roku DIAL sample.
Roku's developer setup documentation separately explains developer-mode
sideloading. These facts do not document that every sideloaded app can be
launched by DIAL.

The current official Roku [manifest reference](https://developer.roku.com/docs/developer-program/getting-started/architecture/channel-manifest.md)
does not list a `dial_title` attribute. The official [development environment
overview](https://developer.roku.com/docs/developer-program/getting-started/architecture/dev-environment.md)
identifies `"dial"` as a launch source, but does not promise arbitrary DIAL
parameters are passed to a sideloaded app. Therefore:

- No `dial_title` is added to this receiver.
- DIAL custom-sideload launch and session URL transfer are **unverified**, not
  assumed supported.
- The DIAL protocol's app launch mechanism is not treated as an arbitrary
  parameter tunnel.
- The workstation test relies on the physical developer installer and manual
  fallback URL. ECP's documented `/launch/dev?...` can be used experimentally
  on a development Roku only; it is not a production mobile launch design.

Roku documents ECP deep linking to installed app IDs, and documents ECP input
events, but these are separate from DIAL. Roku's current ECP page also contains
restrictions on third-party ECP commands. Do not infer production permission
from the fact that a development device may accept a request.

## PixelStream receiver discovery and M4 status

The Android app sends the Roku-documented `ST: roku:ecp` SSDP M-SEARCH and
collects bounded responses asynchronously. The response USN is the discovery
deduplication key; a read-only, timeout-bounded `query/device-info` lookup supplies
the configured device name and display resolution when available. This query is
used only for discovery metadata, never to launch/control the Roku. Receivers may
also be entered by numeric IPv4 address and the last selected receiver is stored
locally. Discovery finds Roku devices, not exclusively devices with PixelStream.

The receiver has **not** yet implemented a PixelStream-specific SSDP
advertisement or always-on discovery/control listener. The Android receiver list
is informational and selection does not establish a stream. The capture service
remains a developer capture test, and the existing workstation ECP launch path
remains development-only.

Official Roku `roStreamSocket` documentation confirms native TCP listen,
accept, receive, and send APIs. This repository does not yet have a validated
BrightScript control protocol or authenticated device identity implementation;
there is no pairing, approval dialog, autonomous streaming, receiver-side
disconnect, or persistent trust. Do not interpret Roku USN, IP, or friendly name
as authentication. Until this work exists, open PixelStream on the Roku
manually; the Android UI does not launch it.

Roku's official ECP documentation says DIAL applies to DIAL-aware first-screen
apps and links a DIAL sample, but does not establish that this custom
sideloaded receiver is launchable by DIAL or accepts custom session data. The
existing `tools/probe_dial.py` performs discovery/app-resource lookup and its
optional launch is a bare POST; it does not demonstrate session parameter
delivery. Cold launch by DIAL remains unresolved and no mobile ECP launch is
implemented.

## Stream

The receiver uses a native SceneGraph `Video` node with `ContentNode` fields
`url` and `streamFormat="hls"`. The demo HTTP server is local to the workstation;
the Roku must be able to route to the workstation IP and port. No TLS, session
token, or audio is provided by this milestone.

`tools/probe_dial.py` sends DIAL SSDP M-SEARCH requests, reads the advertised
Application-URL, and requests the specified app resource. With the explicit
`--launch` option it also makes a bare POST without parameters. It does not
pretend that a sideloaded app is a supported DIAL target, nor does it test
arbitrary session parameter delivery.

## Primary references

- [Roku External Control Protocol, SSDP, DIAL, ECP deep linking](https://developer.roku.com/docs/developer-program/discovery/external-control-api.md)
- [Roku manifest reference](https://developer.roku.com/docs/developer-program/getting-started/architecture/channel-manifest.md)
- [Roku development environment overview](https://developer.roku.com/docs/developer-program/getting-started/architecture/dev-environment.md)
- [Roku SceneGraph Video player course](https://developer.roku.com/videos/courses/rsg/video-player.md)
- [Roku roStreamSocket reference](https://developer.roku.com/docs/references/brightscript/interfaces/rostreamsocket.md)
- [Roku developer setup / sideloading](https://developer.roku.com/dev/docs/developer-setup)
