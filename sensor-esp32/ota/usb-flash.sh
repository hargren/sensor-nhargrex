#!/bin/bash
# From the PC (Git Bash): flash a board over USB with the two-slot layout over-the-air updates
# need (partitions.csv) and the bootloader built with rollback. Needed once per board; afterwards
# updates can go over the air (ota/push.sh). Also the way back if a board ever needs rescuing.
#
#   ota/usb-flash.sh <port>        e.g. ota/usb-flash.sh COM11
set -euo pipefail
port=${1:?usage: ota/usb-flash.sh <port>}
cd "$(dirname "$0")/.."

cargo build
target=C:/t/esp32/xtensa-esp32s3-espidf/debug # target-dir in .cargo/config.toml
bootloader=$(ls -t "$target"/build/esp-idf-sys-*/out/build/bootloader/bootloader.bin | head -1)
espflash flash --port "$port" --flash-size 16mb --partition-table partitions.csv \
    --bootloader "$bootloader" --erase-parts otadata "$target/sensor-esp32"
