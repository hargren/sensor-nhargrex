#!/bin/bash
# From the PC (Git Bash): copy the committed sensor-bridge code to a hub that has no git (az-hub),
# into ~/sensor-nhargrex/sensor-bridge. It sends what's committed (HEAD), not your working copy, so
# line endings are Unix ones and nothing uncommitted goes along. The hub's own settings and keys
# (~/.config) aren't touched.
#
#   sensor-bridge/hub/push.sh <host>             copy only; restart the bridge yourself
#   sensor-bridge/hub/push.sh <host> --restart   copy and restart the bridge
#   sensor-bridge/hub/push.sh <host> --install   copy and run hub/install.sh (add its options after)
#
# First install on a new hub:
#   scp <key>.json <host>:/tmp/  then  sensor-bridge/hub/push.sh <host> --install --uid <uid> --key /tmp/<key>.json
set -euo pipefail
host=${1:?usage: sensor-bridge/hub/push.sh <host> [--restart | --install [options]]}
shift
cd "$(git -C "$(dirname "$0")" rev-parse --show-toplevel)"

git archive --format=tar HEAD sensor-bridge \
    | ssh "$host" 'mkdir -p ~/sensor-nhargrex && tar -x -C ~/sensor-nhargrex && chmod +x ~/sensor-nhargrex/sensor-bridge/hub/*.sh'
echo "copied sensor-bridge at $(git rev-parse --short HEAD) to $host"

case ${1:-} in
    --restart) ssh "$host" 'sudo systemctl restart sensor-bridge && systemctl is-active sensor-bridge' ;;
    --install) shift; ssh -t "$host" '~/sensor-nhargrex/sensor-bridge/hub/install.sh' "$@" ;;
    "") ;;
    *) echo "unknown option: $1" >&2; exit 2 ;;
esac
