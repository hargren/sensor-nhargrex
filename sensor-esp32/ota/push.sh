#!/bin/bash
# From the PC (Git Bash): build the firmware and update a board over the air through its hub.
#
#   ota/push.sh <hub ssh host> <board>        e.g. ota/push.sh az-hub-ts garage
#
# Build after committing, so the version (a.b.c.<commit count>) identifies the code. The board
# must already have the two-slot layout (flashed once over USB with ota/usb-flash.sh).
set -euo pipefail
hub=${1:?usage: ota/push.sh <hub ssh host> <board>}
board=${2:?usage: ota/push.sh <hub ssh host> <board>}
cd "$(dirname "$0")/.."

cargo build
version="$(sed -n 's/^version = "\(.*\)"/\1/p' Cargo.toml | head -1).$(git rev-list --count HEAD)"
if ! git diff --quiet HEAD -- .; then
    echo "Note: uncommitted changes here, so $version doesn't fully identify this build." >&2
fi
elf=C:/t/esp32/xtensa-esp32s3-espidf/debug/sensor-esp32 # target-dir in .cargo/config.toml
tmp=$(mktemp -d)
image="$tmp/sensor-esp32-$version.bin"
espflash save-image --chip esp32s3 --flash-size 16mb "$elf" "$image"

name=$(basename "$image")
scp -q "$image" ota/hub-ota.sh "$hub":/tmp/
rm -rf "$tmp"
ssh "$hub" "bash /tmp/hub-ota.sh '$board' '/tmp/$name' '$version'; rc=\$?; rm -f /tmp/hub-ota.sh '/tmp/$name'; exit \$rc"
