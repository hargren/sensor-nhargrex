#!/bin/bash
# Sets up a Raspberry Pi as a sensor hub like az-hub: Mosquitto for the boards, the bridge to
# Firestore, mDNS, the firewall, SSH hardening, automatic security updates, capped persistent
# logs and the hardware watchdog. Not for the Pi 4 that runs the door service (it refuses to run
# there).
#
# Run it on the hub, as the hub's user (with passwordless sudo, as Raspberry Pi Imager sets up),
# from ~/sensor-nhargrex/sensor-bridge/hub (hub/push.sh puts it there). Safe to run again: it
# changes only what differs, keeps a dated .bak of any file it replaces, and never overwrites the
# bridge's config.toml or an MQTT password.
#
#   hub/install.sh --check                         show what would change, change nothing
#   hub/install.sh --uid <uid> --key <sa.json>     first install: owner's Firebase uid, hub's key
#       [--board garage]...                        the boards' MQTT accounts (default: garage)
#       [--tailscale]                              also install Tailscale (then: sudo tailscale up)
#
# Secrets (the service account key, MQTT passwords) stay in 600 files and are never printed.
set -euo pipefail

usage() { sed -n '11,14p' "$0" | sed 's/^# \{0,1\}//'; exit 2; }

check=0; uid=""; key=""; boards=(); tailscale=0
while (($#)); do
    case $1 in
        --check) check=1 ;;
        --uid) uid=${2:?}; shift ;;
        --key) key=${2:?}; shift ;;
        --board) [[ ${2:?} =~ ^[a-z0-9-]+$ ]] || { echo "board names: a-z, 0-9, -" >&2; exit 2; }
                 boards+=("$2"); shift ;;
        --tailscale) tailscale=1 ;;
        *) usage ;;
    esac
    shift
done

here=$(cd "$(dirname "$0")" && pwd)
files=$here/files
bridge_dir=$(dirname "$here")
venv=$HOME/.venvs/sensor-bridge
cfg_dir=$HOME/.config/sensor-bridge
mqtt_dir=$HOME/.config/mqtt
vars=/etc/sensor-nhargrex/vars
stamp=$(date +%Y%m%d-%H%M%S)
changed=()   # what changed, so the right services are restarted
todo=()      # what's left for the person running it

say() { printf '%s\n' "$*"; }
step() { printf '\n== %s\n' "$*"; }
run() { if ((check)); then say "  would run: $*"; else "$@"; fi; }

[[ $(id -u) -ne 0 ]] || { say "Run it as the hub's user, not root." >&2; exit 1; }
if systemctl cat sensor-nhargrex >/dev/null 2>&1; then
    say "This Pi runs the door service (the Pi 4): its bridge is set up by hand, and this would replace its firewall." >&2
    exit 1
fi
sudo -n true 2>/dev/null || { say "Needs passwordless sudo (the bridge needs it to reboot the hub)." >&2; exit 1; }

# install_file <src> <dest> <mode> <owner:group> <tag>: copy if different, keeping a backup.
install_file() {
    local src=$1 dest=$2 mode=$3 owner=$4 tag=$5
    if sudo test -f "$dest" && sudo cmp -s "$src" "$dest"; then
        say "  ok       $dest"
        return
    fi
    if ((check)); then
        say "  differs  $dest"
        sudo test -f "$dest" && { sudo diff -u "$dest" "$src" | sed 's/^/           /' || true; }
        return 0   # a new file: the test above failed, which mustn't end the script (set -e)
    fi
    sudo test -f "$dest" && sudo cp -p "$dest" "$dest.bak-$stamp"
    sudo install -D -m "$mode" -o "${owner%:*}" -g "${owner#*:}" "$src" "$dest"
    say "  updated  $dest"
    changed+=("$tag")
}
did() { local t; for t in "${changed[@]}"; do [[ $t == "$1" ]] && return 0; done; return 1; }

tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT

step "Packages"
pkgs=(mosquitto mosquitto-clients avahi-daemon libnss-mdns nftables python3-venv unattended-upgrades)
missing=()
for p in "${pkgs[@]}"; do dpkg -s "$p" >/dev/null 2>&1 || missing+=("$p"); done
if ((${#missing[@]})); then
    run sudo apt-get update -q
    run sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -q "${missing[@]}"
else
    say "  ok       ${pkgs[*]}"
fi
if ((tailscale)) && ! command -v tailscale >/dev/null; then
    . /etc/os-release
    run sudo curl -fsSL -o /usr/share/keyrings/tailscale-archive-keyring.gpg \
        "https://pkgs.tailscale.com/stable/debian/$VERSION_CODENAME.noarmor.gpg"
    run sudo curl -fsSL -o /etc/apt/sources.list.d/tailscale.list \
        "https://pkgs.tailscale.com/stable/debian/$VERSION_CODENAME.tailscale-keyring.list"
    run sudo apt-get update -q
    run sudo apt-get install -y -q tailscale
    todo+=("Join the tailnet: sudo tailscale up (it prints a sign-in link)")
fi
tailscale_here=0; command -v tailscale >/dev/null && tailscale_here=1

step "Logs: kept across reboots, at most 100 MB"
install_file "$files/journald-persistent.conf" /etc/systemd/journald.conf.d/persistent.conf 644 root:root journald

step "Hardware watchdog: reset the hub if it hangs"
install_file "$files/watchdog.conf" /etc/systemd/system.conf.d/watchdog.conf 644 root:root watchdog

step "Automatic security updates"
install_file "$files/20auto-upgrades" /etc/apt/apt.conf.d/20auto-upgrades 644 root:root upgrades

step "SSH: keys only"
if [[ -s $HOME/.ssh/authorized_keys ]]; then
    install_file "$files/sshd-hardening.conf" /etc/ssh/sshd_config.d/10-hardening.conf 644 root:root ssh
else
    say "  skipped: $HOME/.ssh/authorized_keys is empty, so key-only SSH would lock you out"
    todo+=("Add your SSH key to ~/.ssh/authorized_keys, then run this again")
fi

step "Firewall"
install_file "$files/nftables.conf" /etc/nftables.conf 755 root:root firewall

step "MQTT accounts and broker"
# Boards: those named, else the ones already set up, else "garage".
if ((${#boards[@]} == 0)); then
    if sudo test -f /etc/mosquitto/passwd; then
        mapfile -t boards < <(sudo cut -d: -f1 /etc/mosquitto/passwd | grep -vx bridge || true)
    fi
    ((${#boards[@]})) || boards=(garage)
fi
{
    say "# Each board publishes only under its own topic; the bridge reads everything."
    for b in "${boards[@]}"; do
        say "user $b"; say "topic write home/$b/#"; say "topic read home/$b/cmd/#"; say ""
    done
    say "user bridge"; say "topic read home/#"; say "topic write home/+/cmd/#"
} >"$tmp/acl"
install_file "$tmp/acl" /etc/mosquitto/acl 640 root:mosquitto mqtt-acl
install_file "$files/mosquitto-local.conf" /etc/mosquitto/conf.d/local.conf 644 root:root mqtt-conf
# Each account's password lives in ~/.config/mqtt/<user>.env (MQTT_USER / MQTT_PASS, mode 600):
# the bridge reads bridge.env; a board's goes into its cfg.toml when it's flashed.
for u in bridge "${boards[@]}"; do
    env=$mqtt_dir/$u.env
    in_passwd=0
    sudo test -f /etc/mosquitto/passwd && sudo grep -q "^$u:" /etc/mosquitto/passwd && in_passwd=1
    if [[ -f $env ]] && ((in_passwd)); then say "  ok       MQTT account $u"; continue; fi
    if ((check)); then say "  missing  MQTT account $u"; continue; fi
    if [[ ! -f $env ]]; then
        if ((in_passwd)); then
            say "  $u is in the broker but $env is missing: not changing its password" >&2
            todo+=("Recreate $env for the MQTT account $u (or remove $u from /etc/mosquitto/passwd and run this again)")
            continue
        fi
        install -d -m 700 "$mqtt_dir"
        (umask 077; printf 'MQTT_USER=%s\nMQTT_PASS=%s\n' "$u" "$(openssl rand -base64 24 | tr -d '/+=')" >"$env")
    fi
    # shellcheck disable=SC1090
    pass=$(. "$env" && printf '%s' "$MQTT_PASS")
    sudo test -f /etc/mosquitto/passwd || { sudo install -m 640 -o root -g mosquitto /dev/null /etc/mosquitto/passwd; }
    sudo mosquitto_passwd -b /etc/mosquitto/passwd "$u" "$pass"   # local only, for a moment
    sudo chown root:mosquitto /etc/mosquitto/passwd && sudo chmod 640 /etc/mosquitto/passwd
    unset pass
    say "  added    MQTT account $u (password in $env)"
    changed+=(mqtt-acl)
    [[ $u == bridge ]] || todo+=("Board $u: put the MQTT_USER / MQTT_PASS from $env into its cfg.toml, with mqtt_url = \"mqtt://$(hostname).local:1883\"")
done

step "Bridge: Python, settings and service"
if [[ -x $venv/bin/python ]]; then
    say "  ok       $venv"
else
    run python3 -m venv "$venv"
fi
if ((check)) && [[ ! -x $venv/bin/pip ]]; then
    say "  missing  Python packages"
elif ((check)); then
    "$venv/bin/pip" install -q --dry-run -r "$bridge_dir/requirements.txt" 2>/dev/null \
        | grep -i "would install" | sed 's/^/  /' || say "  ok       Python packages"
else
    "$venv/bin/pip" install -q -r "$bridge_dir/requirements.txt"
    say "  ok       Python packages"
fi

if [[ -n $key ]]; then
    [[ -f $key ]] || { say "No such key file: $key" >&2; exit 1; }
    dest=$cfg_dir/$(basename "$key")
    if ((check)); then say "  would copy the key to $dest"
    else install -d -m 700 "$cfg_dir"; install -m 600 "$key" "$dest"; say "  key      $dest (600)"; fi
    key=$dest
fi
# The bridge reads GOOGLE_APPLICATION_CREDENTIALS and GOOGLE_USER_ID from $vars (as on the Pi 4).
if sudo test -f "$vars"; then sudo cat "$vars" >"$tmp/vars"; else : >"$tmp/vars"; fi
set_var() {
    grep -v "^$1=" "$tmp/vars" >"$tmp/vars.new" || true
    printf '%s=%s\n' "$1" "$2" >>"$tmp/vars.new"
    mv "$tmp/vars.new" "$tmp/vars"
}
[[ -n $key ]] && set_var GOOGLE_APPLICATION_CREDENTIALS "$key"
[[ -n $uid ]] && set_var GOOGLE_USER_ID "$uid"
if grep -q '^GOOGLE_APPLICATION_CREDENTIALS=.' "$tmp/vars" && grep -q '^GOOGLE_USER_ID=.' "$tmp/vars"; then
    if sudo test -f "$vars" && sudo cmp -s "$tmp/vars" "$vars"; then say "  ok       $vars"
    elif ((check)); then say "  differs  $vars (not shown: it names the owner)"
    else
        sudo test -f "$vars" && sudo cp -p "$vars" "$vars.bak-$stamp"
        sudo install -D -m 640 -o root -g "$(id -gn)" "$tmp/vars" "$vars"
        say "  updated  $vars"; changed+=(bridge)
    fi
    ready=1
else
    say "  missing  $vars needs the owner's uid and the hub's key: run with --uid and --key"
    todo+=("Give the owner's Firebase uid and the hub's service account key: --uid <uid> --key <file>")
    ready=0
fi

if [[ -f $cfg_dir/config.toml ]]; then
    say "  ok       $cfg_dir/config.toml (yours: never overwritten)"
elif ((check)); then
    say "  missing  $cfg_dir/config.toml"
else
    services='["mosquitto", "sensor-bridge"]'
    ((tailscale_here)) && services='["mosquitto", "sensor-bridge", "tailscaled"]'
    install -d -m 700 "$cfg_dir"
    # A hub like this has no door service, so the bridge reboots it when the app asks.
    sed -e 's/^reboot = false/reboot = true/' \
        -e "s/^services = .*/services = $services/" \
        "$bridge_dir/config.example.toml" >"$cfg_dir/config.toml"
    say "  created  $cfg_dir/config.toml"
    todo+=("Edit $cfg_dir/config.toml: hub_name, share_with / share_name / share_admins, the board's location and device names")
fi

# The unit names the user and paths; fill in this hub's.
sed -e "s|^User=.*|User=$(id -un)|" -e "s|^Group=.*|Group=$(id -gn)|" \
    -e "s|/home/nhargre1/.venvs/sensor-bridge|$venv|" \
    -e "s|/home/nhargre1/sensor-nhargrex/sensor-bridge|$bridge_dir|" \
    "$bridge_dir/sensor-bridge.service" >"$tmp/sensor-bridge.service"
install_file "$tmp/sensor-bridge.service" /etc/systemd/system/sensor-bridge.service 644 root:root bridge-unit

step "Services"
svc() { run sudo systemctl "$@"; }
for s in avahi-daemon mosquitto nftables unattended-upgrades; do
    systemctl is-enabled -q "$s" 2>/dev/null && say "  ok       $s enabled" || svc enable --now "$s"
done
# A Pi has no clock battery: until NTP sets the clock, Google refuses the bridge's sign-in (and it
# stays stuck). This makes time-sync.target, which the bridge waits for, mean "the clock is set".
systemctl is-enabled -q systemd-time-wait-sync 2>/dev/null && say "  ok       systemd-time-wait-sync enabled" \
    || svc enable systemd-time-wait-sync
if did journald; then
    svc restart systemd-journald; run sudo journalctl --flush
fi
did watchdog && svc daemon-reexec   # systemd reads system.conf.d again and starts the watchdog
if did ssh; then
    sudo sshd -t && svc reload ssh
fi
if did firewall; then
    sudo nft -c -f /etc/nftables.conf
    run sudo nft -f /etc/nftables.conf
    ((tailscale_here)) && svc restart tailscaled   # "flush ruleset" also removed Tailscale's rules
fi
if did mqtt-conf; then svc restart mosquitto
elif did mqtt-acl; then svc reload mosquitto; fi
did bridge-unit && svc daemon-reload
if ((ready)); then
    systemctl is-enabled -q sensor-bridge 2>/dev/null || svc enable sensor-bridge
    if did bridge || did bridge-unit || did mqtt-conf || ! systemctl is-active -q sensor-bridge; then
        svc restart sensor-bridge
    else
        say "  ok       sensor-bridge running (restart it yourself after updating its code)"
    fi
fi

step "Done"
((check)) && say "  (--check: nothing was changed)"
if ((!check)); then
    systemctl is-active -q sensor-bridge 2>/dev/null && say "  sensor-bridge: running" || say "  sensor-bridge: not running"
    say "  logs on the SD card: $(journalctl --disk-usage 2>/dev/null | grep -o '[0-9.]*[KMG]' | head -1)"
fi
if ((${#todo[@]})); then
    say ""; say "Still to do:"
    for t in "${todo[@]}"; do say "  - $t"; done
fi
