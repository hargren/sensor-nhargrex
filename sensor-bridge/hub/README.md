# A new hub

`install.sh` sets up a Raspberry Pi (any model from the Zero 2 W to the Pi 5, on Raspberry Pi OS Lite
64-bit) as a sensor hub like az-hub (a Pi Zero 2 W): the boards' Mosquitto broker, the bridge to Firestore, mDNS (so boards find `<hub>.local`), the firewall, key-only
SSH, automatic security updates, logs kept across reboots, the hardware watchdog, and a bridge that waits until the clock is set. It isn't for `raspberrypi`, the Pi 4
that runs the door service: it would replace that Pi's firewall, so it refuses to run where the
door service is installed.

| File | Installed as |
|---|---|
| `files/nftables.conf` | `/etc/nftables.conf`: nothing comes in but SSH (local network and Tailscale), MQTT and mDNS from private addresses, and Tailscale |
| `files/mosquitto-local.conf` | `/etc/mosquitto/conf.d/local.conf`: passwords required; the ACL (`/etc/mosquitto/acl`) is made from the board names |
| `files/sshd-hardening.conf` | `/etc/ssh/sshd_config.d/10-hardening.conf`: keys only, no root (skipped until `~/.ssh/authorized_keys` has a key) |
| `files/journald-persistent.conf` | `/etc/systemd/journald.conf.d/persistent.conf`: logs on the SD card, at most 100 MB, always 2 GB free, kept a month, written every minute |
| `files/watchdog.conf` | `/etc/systemd/system.conf.d/watchdog.conf`: the hardware watchdog, so a hub that hangs for 15 s resets itself (it can't help if the hub loses power or its network) |
| `files/20auto-upgrades` | `/etc/apt/apt.conf.d/20auto-upgrades`: daily security updates |
| `../sensor-bridge.service` | `/etc/systemd/system/sensor-bridge.service`, with the hub's user and paths |

It also makes the bridge's Python environment, an MQTT account for the bridge and one per board
(random passwords in `~/.config/mqtt/<name>.env`, mode 600), `/etc/sensor-nhargrex/vars` (the
owner's uid and the hub's key) and, the first time only, `~/.config/sensor-bridge/config.toml` from
`config.example.toml` with `reboot = true`.

It's safe to run again: it changes only what differs, keeps a dated `.bak-` copy of any file it
replaces, never overwrites `config.toml` or an MQTT password, and restarts only what changed.
`--check` shows what it would change and changes nothing.

## Steps

1. **Raspberry Pi Imager:** Raspberry Pi OS Lite (64-bit). In its settings: the hostname (e.g.
   `az-hub`), the user `nhargre1` with your SSH public key, the Wi-Fi, the time zone.
2. **A service account for the hub** (Google Cloud, project `sensors-nhargrex`), with only the roles
   Cloud Firestore User, Firebase Cloud Messaging Admin and Firebase Authentication Viewer. Make a
   key and keep it off the PC once it's on the hub.
3. **From the PC** (Git Bash, in the repo):
   ```
   scp <key>.json <hub>:/tmp/
   sensor-bridge/hub/push.sh <hub> --install --uid <owner's Firebase uid> --key /tmp/<key>.json --board garage --tailscale
   ssh <hub> rm /tmp/<key>.json
   ```
4. **Do what it lists under "Still to do":** `sudo tailscale up`, the names and sharing in
   `config.toml` (then `sudo systemctl restart sensor-bridge`), and the board's MQTT login from
   `~/.config/mqtt/<board>.env` into the board's `cfg.toml` with `mqtt_url = "mqtt://<hub>.local:1883"`
   (see `sensor-esp32/ota/README.md`).

## Updating a hub's code

`sensor-bridge/hub/push.sh <hub> --restart` copies the committed `sensor-bridge` folder (not your
working copy) and restarts the bridge. Hubs have no git and no GitHub credentials on purpose.
