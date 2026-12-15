# Repository guidance

PixelStream is a local-network-only phone-to-Roku mirroring project.

- Milestone 1 includes the native Android screen-capture sender under `android/`;
  retain the workstation harnesses as test tools and preserve the Roku receiver.
- Keep Roku code native BrightScript/SceneGraph and tooling in Python's standard
  library plus ordinary system tools.
- Before completing any Roku-related task, run `npm run check:roku` to validate
  native BrightScript syntax. BrighterScript is a development-only syntax
  checker; do not use its language extensions or transpilation.
- Never check in device addresses, passwords, credentials, or generated packages.
- Treat Roku DIAL behavior as unsupported unless verified against authoritative
  documentation and real hardware. Do not use ECP as a production mobile launch
  mechanism.
- Validate and bound any externally supplied launch data. Do not log secrets.
- Keep documentation explicit about what has and has not been tested on a Roku.
- Android capture is local-network only; never transmit captured content to an
  external service or persist frames. Distinguish automated tests from physical
  device results.
- Android development requires JDK 17 and Android SDK platform/build tools 35.

# Version Control
- This repo is using JJ version control
- Always add a description explaining what changes have been made
- Unless told otherwise, move the main bookmark to the current change at the end of an edit and run `jj git push` to push main to the repo
