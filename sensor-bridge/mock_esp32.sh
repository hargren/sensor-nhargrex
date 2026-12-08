#!/usr/bin/env bash
# Pretends to be an ESP32 sensor board, publishing what the firmware will publish, so the bridge
# can be tested without hardware. Runs on the Pi with the board's own MQTT account.
#
#   ./mock_esp32.sh [board] [interval_s]        e.g. ./mock_esp32.sh basement 60
#
# Stopping it (Ctrl-C or kill) publishes "offline", as the broker does for a real board.
set -euo pipefail
board=${1:-basement}
interval=${2:-60}
. ~/.config/mqtt/"$board".env  # MQTT_USER / MQTT_PASS for this board
pub() { mosquitto_pub -h localhost -u "$MQTT_USER" -P "$MQTT_PASS" -q 1 "$@"; }

pub -r -t "home/$board/info" -m '{"mac":"02:00:00:00:00:01","ip":"127.0.0.1","firmware":"mock","chip":"none"}'
pub -r -t "home/$board/status" -m online
pub -r -t "home/$board/climate/status" -m ok
trap 'pub -r -t "home/$board/status" -m offline; echo "mock $board: offline"; exit 0' INT TERM
echo "mock $board: online, a reading every $interval s"

start=$(date +%s)
while true; do
  # Slow waves plus a little noise, so each hour's min/avg/max differ.
  read -r temp_c temp_f humidity < <(awk -v t="$(date +%s)" -v r="$RANDOM" 'BEGIN { srand(r)
      c = 18.5 + 1.5 * sin(t / 3600.0) + rand() * 0.3
      printf "%.2f %.2f %.1f\n", c, c * 9 / 5 + 32, 42 + 4 * sin(t / 5400.0) + rand() }')
  pub -r -t "home/$board/climate/state" -m "{\"temp_c\":$temp_c,\"temp_f\":$temp_f,\"humidity\":$humidity,\"pressure_hpa\":949.9,\"rssi\":-50,\"uptime_s\":$(( $(date +%s) - start ))}"
  sleep "$interval" & wait $!  # so the trap runs straight away
done
