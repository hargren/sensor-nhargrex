# Over-the-air firmware updates

A board can be updated through its hub, without opening its enclosure or plugging it in.

```
PC: build, save the image ──scp──> hub: hub-ota.sh ──MQTT command──> board
                                    serves the image over HTTP <──── downloads it
```

1. `push.sh` builds the firmware, saves it as an image (`espflash save-image`) and copies it with
   `hub-ota.sh` to the hub over ssh (Tailscale works).
2. `hub-ota.sh` serves the image on port 8070 for this update only (a firewall rule lets the local
   network in, and is removed afterwards), then publishes `<url> <sha256> <version>` on
   `home/<board>/cmd/ota` with the bridge's MQTT login (the only one allowed to write commands).
3. The board downloads the image into its other app slot, checks the SHA-256, makes it the boot
   slot and restarts. Progress shows on `home/<board>/ota`. A request for the version already
   running is ignored.
4. The new firmware is on trial: once it has reached the broker it keeps itself
   (`running <version>`). If it can't within 5 minutes, it restarts and the bootloader goes back to
   the previous firmware. Any failure before the restart leaves the old firmware running.
5. `hub-ota.sh` finishes when the board's `info` shows the new version; the app's hub screen shows
   it under Boards (e.g. `garage  online · v0.3.0.120`).

## Commands (Git Bash, from `sensor-esp32`)

Once per board, over USB: the two-slot flash layout (`partitions.csv`) and the bootloader with
rollback. Also the way back for a board that ever needs rescuing.

```
ota/usb-flash.sh COM11
```

Then, after committing (the version's last part is the commit count, so commit first):

```
ota/push.sh az-hub-ts garage
```

## Notes

- The image travels as plain HTTP on the local network. The checksum in the command (from the
  hub, over MQTT with a password) is what makes sure the board only installs the image meant.
- Debug builds are about 1.4 MB; each app slot is 4 MB.
- **An update that adds a Wi-Fi network can move the board off the hub's network.** The new
  firmware joins the strongest network it knows, so if that's one the hub isn't on, it can't reach
  the broker, and after 5 minutes it goes back to the old firmware. This happened at the ski condo:
  the board knew only the phone hotspot, so the hub had to join the hotspot for the download, but
  the new firmware then joined the condo's stronger network. The fix was to move the hub to the
  condo network the moment the board published `installed ...`. The move has to run on the hub, not
  over ssh, since moving cuts the ssh session: a `systemd-run` unit that polls a `mosquitto_sub` log
  for `installed`, then runs `nmcli con up <network>`. (Don't use `mosquitto_sub | grep -m1`: the
  pipeline doesn't end until `mosquitto_sub` does, which is never.) Run `hub-ota.sh` itself under
  `systemd-run` too. Simpler still, when a data cable is at hand: `usb-flash.sh`.
- `espflash flash` without `usb-flash.sh`'s options would put back the default single-slot layout
  and bootloader: over-the-air updates would then fail (safely) until `usb-flash.sh` is run.
