# Repository guidance

PixelStream is a local-network-only phone-to-Roku mirroring project.

- Milestone 1 includes the native Android screen-capture sender under `android/`;
  retain the workstation harnesses as test tools and preserve the Roku receiver.
- Keep Roku code native BrightScript/SceneGraph and tooling in Python's standard
  library plus ordinary system tools.
- Before completing any Roku-related task, run `npm run check:roku` to validate
  native BrightScript syntax. BrighterScript is a development-only syntax
  checker; do not use its language extensions or transpilation.
- Never compare two `roSGNode` objects using `=` or `<>`. Validate both
  references against `invalid` first, then compare them with `isSameNode()`.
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

# Mobile Development
- To build, install, and launch this project with a connected device use
```./gradlew assembleDebug testDebugUnitTest && \
adb install -r app/build/outputs/apk/debug/app-debug.apk && \
adb shell am start -n org.pixelstream/.MainActivity```
at the end of editing the mobile app, build and push the installation to an available device.
