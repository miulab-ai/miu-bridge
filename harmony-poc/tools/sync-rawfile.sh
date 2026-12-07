#!/bin/sh
# The app ships the daemon as a rawfile (ArkTS reads it and pushes it over hdc).
# Run this after editing tools/bridge_daemon.sh, then rebuild the HAP.
cd "$(dirname "$0")/.." || exit 1
cp tools/bridge_daemon.sh app/entry/src/main/resources/rawfile/bridge_daemon.sh
echo "synced tools/bridge_daemon.sh -> app rawfile"
