# Repository guidance

PixelStream is a local-network-only phone-to-Roku mirroring project.

- Milestone 0 is a Linux workstation proof of concept only. Do not add Android
  application code until explicitly requested.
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

# Version Control
- This repo is using JJ version control
- Always add a description explaining what changes have been made
- Unless told otherwise, move the main bookmark to the current change at the end of an edit and run `jj git push` to push main to the repo
