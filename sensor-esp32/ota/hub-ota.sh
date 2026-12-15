#!/bin/bash
# Runs ON THE HUB: offer a firmware image to one board over the local network and wait for the
# board to come back running it. Normally started by push.sh from the PC (see README.md).
#
#   hub-ota.sh <board> <image.bin> <version>
#
# The image is served over plain HTTP on port 8070 only while this runs: a firewall rule lets the
# local network reach that port, and is removed again at the end. The board checks the image's
# SHA-256 (sent in the MQTT command) before using it, and keeps its old firmware if anything fails.
set -euo pipefail

board=${1:?usage: hub-ota.sh <board> <image.bin> <version>}
image=${2:?usage: hub-ota.sh <board> <image.bin> <version>}
version=${3:?usage: hub-ota.sh <board> <image.bin> <version>}
port=8070
wait_s=300

set -a
# shellcheck disable=SC1090
. ~/.config/mqtt/bridge.env # MQTT_USER / MQTT_PASS (may write home/+/cmd/#, read home/#)
set +a
mqtt=(-h localhost -u "$MQTT_USER" -P "$MQTT_PASS")

sha=$(sha256sum "$image" | cut -d' ' -f1)
ip=$(hostname -I | awk '{print $1}')
dir=$(mktemp -d)
cp "$image" "$dir/firmware.bin"
chmod 755 "$dir"

server=""
watcher=""
cleanup() {
    [ -n "$server" ] && kill "$server" 2>/dev/null || true
    [ -n "$watcher" ] && kill "$watcher" 2>/dev/null || true
    for h in $(sudo nft -a list chain inet filter input | awk '/comment "ota"/ {print $NF}'); do
        sudo nft delete rule inet filter input handle "$h"
    done
    rm -rf "$dir"
}
trap cleanup EXIT

sudo nft insert rule inet filter input ip saddr '{ 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16 }' \
    tcp dport "$port" accept comment '"ota"'
python3 -m http.server "$port" --bind "$ip" --directory "$dir" >/dev/null 2>&1 &
server=$!
sleep 1

echo "Offering $board firmware $version ($(stat -c %s "$image") bytes, sha256 $sha) at http://$ip:$port/"
# Progress from the board, as it happens.
mosquitto_sub "${mqtt[@]}" -t "home/$board/ota" -v &
watcher=$!
mosquitto_pub "${mqtt[@]}" -q 1 -t "home/$board/cmd/ota" -m "http://$ip:$port/firmware.bin $sha $version"

# Done when the board's info (sent each time it connects) shows the new version.
deadline=$((SECONDS + wait_s))
while [ $SECONDS -lt $deadline ]; do
    info=$(timeout 5 mosquitto_sub "${mqtt[@]}" -t "home/$board/info" -C 1 2>/dev/null || true)
    if [[ $info == *"\"firmware\":\"$version\""* ]]; then
        sleep 3 # its "running ..." confirmation
        echo "Done: $board is running $version"
        exit 0
    fi
    sleep 5
done
echo "No sign of $version on $board after $wait_s s: it keeps (or has gone back to) its old firmware." >&2
exit 1
