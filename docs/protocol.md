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
- [Roku developer setup / sideloading](https://developer.roku.com/dev/docs/developer-setup)
