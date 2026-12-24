#!/usr/bin/env python3
"""sensor-bridge: passes readings from the ESP32 sensor boards (MQTT) to Firestore.

Runs on the Raspberry Pi as the sensor-bridge systemd service; see README.md. The decisions about
what to write and when are in bridge_core.py; this file connects them to MQTT and Firestore.
"""
from __future__ import annotations

import argparse
import fcntl
import json
import logging
import os
import queue
import shutil
import signal
import subprocess
import threading
import time
import tomllib
from datetime import datetime, timedelta, timezone
from pathlib import Path

import paho.mqtt.client as mqtt

from bridge_core import Alert, Bridge, Write

log = logging.getLogger("sensor-bridge")

TOPICS = ["home/+/status", "home/+/info", "home/+/+/state", "home/+/+/status"]
TICK_S = 30  # write completed hours, spot stale sensors, retry failed writes
SAVE_STATE_S = 10 * 60  # save the hours in progress (also saved on stop)
REWATCH_S = 60 * 60  # renew the Firestore listener now and then, in case it has quietly died
# ... but only when Firestore answers: a listener closed while offline leaves a thread behind that
# keeps reconnecting and starting threads, until the service has none left (December 2026).
REWATCH_RETRY_S = 5 * 60
# If threads pile up anyway, exit; systemd starts the bridge again (Restart=always), clean. Normally
# about 13; systemd allows a Pi Zero's service 171.
THREAD_LIMIT = 100
BURST_WAIT_S = 0.2  # messages arriving this close together are handled (and written) together
BURST_MAX = 200
ALERT_RETRY_FOR = timedelta(hours=1)  # keep retrying an alert that couldn't be sent for this long
ALERT_CHANNEL = "alerts"  # the app's notification channel (Notifications.kt)


def utcnow() -> datetime:
    return datetime.now(timezone.utc)


def read_env_file(path: Path) -> dict[str, str]:
    """KEY=value lines, as in ~/.config/mqtt/bridge.env."""
    values = {}
    for line in path.read_text().splitlines():
        line = line.strip()
        if line and not line.startswith("#") and "=" in line:
            key, value = line.split("=", 1)
            values[key.removeprefix("export ").strip()] = value.strip().strip("'\"")
    return values


def thread_count() -> int:
    """This process's threads, as systemd counts them (gRPC's own included)."""
    try:
        return len(os.listdir("/proc/self/task"))
    except OSError:
        return threading.active_count()


def wifi_link(device: str = "wlan0") -> dict | None:
    """The hub's Wi-Fi from NetworkManager: {"ssid": ... or None, "ip": ... or None}, or None if it
    can't be read. While NetworkManager is (re)connecting, the SSID is the one it's joining."""
    def nmcli(*args) -> list[str]:
        r = subprocess.run(["nmcli", "-t", "-g", *args], capture_output=True, text=True, timeout=10)
        if r.returncode != 0:
            raise OSError(r.stderr.strip())
        return r.stdout.splitlines()

    try:
        state, connection, *ips = nmcli("GENERAL.STATE,GENERAL.CONNECTION,IP4.ADDRESS", "dev", "show", device) + ["", ""]
        code = int(state.split()[0]) if state.split() else 0
        if code < 40 or not connection:  # 30 disconnected, 20 unavailable: not on (or joining) Wi-Fi
            return {"ssid": None, "ip": None}
        ssid = (nmcli("802-11-wireless.ssid", "con", "show", connection) or [connection])[0] or connection
        ip = next((a.split("|")[0].split("/")[0] for a in ips if a), None)
        return {"ssid": ssid, "ip": ip}
    except (OSError, ValueError, subprocess.SubprocessError):
        return None


def system_info(services: list[str]) -> dict:
    """What the hub document reports about the Pi when it answers a refresh."""
    states = {}
    for name in services:
        try:
            r = subprocess.run(["systemctl", "is-active", name], capture_output=True, text=True, timeout=5)
            states[name] = r.stdout.strip() or "unknown"
        except (OSError, subprocess.SubprocessError):
            states[name] = "unknown"
    stats = {}
    try:
        stats["cpu_temp_c"] = round(int(Path("/sys/class/thermal/thermal_zone0/temp").read_text()) / 1000, 1)
    except (OSError, ValueError):
        pass
    try:
        stats["disk_free_gb"] = round(shutil.disk_usage("/").free / 1e9, 1)
    except OSError:
        pass
    try:
        mem = dict(line.split(":", 1) for line in Path("/proc/meminfo").read_text().splitlines() if ":" in line)
        stats["mem_used_mb"] = (int(mem["MemTotal"].split()[0]) - int(mem["MemAvailable"].split()[0])) // 1024
        stats["uptime_s"] = int(float(Path("/proc/uptime").read_text().split()[0]))
    except (OSError, KeyError, ValueError):
        pass
    return {"services": states, "stats": stats, "network": wifi_link()}


class Firestore:
    """Writes the bridge's documents in batches; in dry-run mode it only logs them. Failed writes
    are kept and retried, later writes to the same document folded into them."""

    def __init__(self, dry_run: bool):
        import firebase_admin
        from firebase_admin import firestore

        firebase_admin.initialize_app()  # credentials from GOOGLE_APPLICATION_CREDENTIALS
        self.db = firestore.client()
        self.dry_run = dry_run
        self.pending: dict[str, Write] = {}
        self.online: bool | None = None  # whether the last write went through; see take_online

    def commit(self, writes: list[Write]) -> None:
        for w in writes:
            old = self.pending.get(w.path)
            if old is not None and isinstance(old.merge, list) and isinstance(w.merge, list):
                w = Write(w.path, {**old.data, **w.data}, sorted(set(old.merge) | set(w.merge)))
            self.pending[w.path] = w
        if not self.pending:
            return
        batch = list(self.pending.values())
        names = ", ".join(w.path.split("/", 2)[2] for w in batch)  # without sensors/<uid>/
        if self.dry_run:
            for w in batch:
                log.info("dry run, not written: %s %s", w.path.split("/", 2)[2],
                         json.dumps(w.data, default=str, sort_keys=True))
            self.pending.clear()
            return
        try:
            b = self.db.batch()
            for w in batch:
                b.set(self.db.document(w.path), w.data, merge=w.merge)
            b.commit()
            self.pending.clear()
            self.online = True
            log.info("wrote %s", names)
        except Exception as e:  # network trouble etc.: keep them and retry on the next tick
            self.online = False
            log.warning("Firestore write failed (%s); will retry: %s", e, names)

    def take_online(self) -> bool | None:
        """Whether the last write since the previous call went through (None: nothing was written)."""
        online, self.online = self.online, None
        return online

    def reachable(self, uid: str) -> bool:
        """Whether Firestore answers now: one quick read, no retries."""
        if self.dry_run:
            return True
        try:
            self.db.collection("sensorsRefreshRequest").document(uid).get(timeout=15, retry=None)
            return True
        except Exception as e:
            log.info("Firestore not reachable (%s)", str(e)[:120])
            return False

    def watch_refresh(self, uid: str, events: queue.Queue):
        """Listens to sensorsRefreshRequest/<uid>, the document the app writes when it opens."""

        def on_snapshot(docs, changes, read_time):
            for doc in docs:
                if doc.exists:
                    d = doc.to_dict() or {}
                    events.put(("refresh", d.get("r_ts"), d.get("r_cmd")))

        return self.db.collection("sensorsRefreshRequest").document(uid).on_snapshot(on_snapshot)

    def watch_alert_settings(self, uid: str, events: queue.Queue):
        """Listens to sensors/<uid>/alerts: each device's alert thresholds, set in the app."""

        def on_snapshot(docs, changes, read_time):
            events.put(("alert_settings", {doc.id: doc.to_dict() or {} for doc in docs}))

        return self.db.collection("sensors").document(uid).collection("alerts").on_snapshot(on_snapshot)

    def seed_sharing(self, uid: str, emails: list[str], name: str, admins: list[str] = ()) -> None:
        """Shares the sensors with these emails (config share_with) if they've never been shared:
        after that the owner's app is in charge, so a viewer the owner removed isn't added back.
        [admins] (config share_admins), those of them who may also reboot and shut down the hub."""
        from google.api_core.exceptions import AlreadyExists

        emails = sorted({e.strip().lower() for e in emails if e.strip()})
        admins = sorted({e.strip().lower() for e in admins if e.strip()} & set(emails))
        if not emails or self.dry_run:
            return
        try:
            self.db.collection("sensorsAccess").document(uid).create(
                {"name": name, "viewers": emails, "notify": emails, "admins": admins})
            log.info("shared these sensors with %d people from the config", len(emails))
        except AlreadyExists:
            log.info("sharing already set up; the app manages it")
        except Exception as e:  # e.g. offline at start: try again at the next start
            log.warning("couldn't set up sharing from the config: %s", e)


class Notifier:
    """Sends alerts with FCM to the owner and to the people they've shared their sensors with who
    want the alerts (sensorsAccess/<uid>.notify), at the tokens the app saves in fcmTokens/<uid>.
    A delivery that fails (no network, say) is retried on the next tick for up to an hour."""

    def __init__(self, db, uid: str, dry_run: bool):
        self.db, self.uid, self.dry_run = db, uid, dry_run
        self.pending: list[tuple[Alert, set]] = []  # an alert and the uids it has reached
        self.uids: dict[str, str] = {}  # viewer email -> uid

    def send(self, alerts: list[Alert], now: datetime) -> None:
        self.pending += [(a, set()) for a in alerts]
        if not self.pending:
            return
        try:
            recipients = self._recipients()
        except Exception as e:
            log.warning("alerts not sent (%s); will retry", e)
            recipients = []
        unsent = []
        for a, reached in self.pending:
            for uid, who in recipients:
                if uid in reached:
                    continue
                try:
                    self._send(a, uid)
                    reached.add(uid)
                    log.info("alert %s to %s: %s / %s", "logged (dry run)" if self.dry_run else "sent", who,
                             a.title, a.body)
                except Exception as e:  # network trouble, no token yet, ...
                    log.warning("alert not sent to %s (%s); will retry: %s", who, e, a.title)
            if recipients and all(uid in reached for uid, _ in recipients):
                continue
            if now - a.created > ALERT_RETRY_FOR:
                log.warning("alert dropped, not sent to everyone for an hour: %s", a.title)
                continue
            unsent.append((a, reached))
        self.pending = unsent

    def _recipients(self) -> list[tuple[str, str]]:
        """(uid, who for the log): the owner, then the viewers who want the alerts and have signed in."""
        from firebase_admin import auth

        recipients = [(self.uid, "owner")]
        doc = self.db.collection("sensorsAccess").document(self.uid).get()
        for email in (doc.to_dict() or {}).get("notify", []) if doc.exists else []:
            if email not in self.uids:
                try:
                    self.uids[email] = auth.get_user_by_email(email).uid
                except auth.UserNotFoundError:
                    continue  # hasn't signed in to the app yet
            if self.uids[email] != self.uid:
                recipients.append((self.uids[email], email))
        return recipients

    def _send(self, a: Alert, uid: str) -> None:
        if self.dry_run:
            return
        from firebase_admin import messaging

        doc = self.db.collection("fcmTokens").document(uid).get()
        token = (doc.to_dict() or {}).get("token") if doc.exists else None
        if not token:
            raise RuntimeError("no FCM token: the app hasn't been signed in")
        messaging.send(messaging.Message(
            token=token,
            notification=messaging.Notification(title=a.title, body=a.body),
            android=messaging.AndroidConfig(
                priority="high", notification=messaging.AndroidNotification(channel_id=ALERT_CHANNEL)),
            data={"device": a.device, "kind": a.kind},
        ))


def reboot_hub(command: str = "reboot") -> None:
    """Reboots this computer (the app's "Reboot the hub", on a hub with no door service), or with
    "poweroff" shuts it down ("Shut down the hub"). The service runs as the hub's user, which may run
    these through sudo without a password."""
    try:
        out = subprocess.run(["sudo", "-n", f"/usr/sbin/{command}"], capture_output=True, text=True, timeout=30)
        if out.returncode != 0:
            log.error("%s failed: %s", command, out.stderr.strip() or out.returncode)
    except (OSError, subprocess.TimeoutExpired) as e:
        log.error("%s failed: %s", command, e)


def save_state(path: Path, bridge: Bridge) -> None:
    try:
        path.parent.mkdir(parents=True, exist_ok=True)
        tmp = path.with_suffix(".tmp")
        tmp.write_text(json.dumps(bridge.save_state(utcnow())))
        tmp.replace(path)
    except OSError as e:
        log.warning("could not save %s: %s", path, e)


def main() -> int:
    ap = argparse.ArgumentParser(description="Pass ESP32 sensor readings from MQTT to Firestore.")
    ap.add_argument("--config", type=Path, default=Path("~/.config/sensor-bridge/config.toml").expanduser())
    ap.add_argument("--state", type=Path, default=Path("~/.local/state/sensor-bridge/state.json").expanduser())
    ap.add_argument("--dry-run", action="store_true", help="log the Firestore writes instead of making them")
    ap.add_argument("-v", "--verbose", action="store_true", help="also log every MQTT message")
    args = ap.parse_args()
    logging.basicConfig(level=logging.DEBUG if args.verbose else logging.INFO, format="%(levelname)s %(message)s")
    for noisy in ("google", "urllib3", "grpc"):
        logging.getLogger(noisy).setLevel(logging.WARNING)

    # One bridge at a time: two would keep knocking each other off the broker (same client id).
    args.state.parent.mkdir(parents=True, exist_ok=True)
    lock = open(args.state.with_suffix(".lock"), "w")
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        raise SystemExit(f"another sensor-bridge is already running ({lock.name} is locked)")

    cfg = tomllib.loads(args.config.read_text()) if args.config.exists() else {}
    uid = cfg.get("uid") or os.environ.get("GOOGLE_USER_ID")
    if not uid:
        raise SystemExit("no uid: set uid in the config file or GOOGLE_USER_ID")
    creds = read_env_file(Path(cfg.get("mqtt_env", "~/.config/mqtt/bridge.env")).expanduser())
    services = cfg.get("services", ["mosquitto", "sensor-nhargrex", "sensor-bridge"])
    wifi = cfg.get("wifi_device", "wlan0")
    # Reboot the hub when the app asks (r_cmd 3): only where no door service does it (az-hub).
    reboots = cfg.get("reboot", False) is True
    # Shut the hub down when the app asks (r_cmd 4): on every hub, unless the config says not to.
    shutdowns = cfg.get("shutdown", True) is not False

    now = utcnow()
    bridge = Bridge(uid, cfg.get("hub_id", "pi"), cfg.get("hub_name", "Hub"), now,
                    cfg.get("devices", {}), cfg.get("locations", {}), cfg.get("alerts", {}))
    log.info("alerts below %g °F and above %g °F unless the app sets a sensor's own",
             bridge.alert_defaults["low_f"], bridge.alert_defaults["high_f"])
    store = Firestore(args.dry_run)
    store.seed_sharing(uid, cfg.get("share_with", []), cfg.get("share_name") or cfg.get("hub_name", "Shared sensors"),
                       cfg.get("share_admins", []))
    notifier = Notifier(store.db, uid, args.dry_run)
    events: queue.Queue = queue.Queue()

    writes = bridge.start(now, system_info(services))
    if args.state.exists():
        try:
            writes += bridge.load_state(json.loads(args.state.read_text()), now)
        except (OSError, ValueError, KeyError, TypeError) as e:
            log.warning("ignoring %s: %s", args.state, e)
    store.commit(writes)

    def on_connect(client, userdata, flags, reason_code, properties):
        log.info("MQTT connected: %s", reason_code)
        client.subscribe([(t, 1) for t in TOPICS])  # (re)subscribing also replays the retained messages

    client = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id="sensor-bridge")
    client.username_pw_set(creds["MQTT_USER"], creds["MQTT_PASS"])
    client.on_connect = on_connect
    client.on_disconnect = lambda c, u, f, reason_code, p: log.warning("MQTT disconnected: %s", reason_code)
    client.on_message = lambda c, u, m: events.put(("mqtt", m.topic, m.payload, m.retain))
    client.reconnect_delay_set(1, 30)
    client.connect_async(cfg.get("mqtt_host", "localhost"), cfg.get("mqtt_port", 1883), keepalive=60)
    client.loop_start()

    watches = [store.watch_refresh(uid, events), store.watch_alert_settings(uid, events)]
    watched_at = last_tick = last_save = time.monotonic()
    for sig in (signal.SIGTERM, signal.SIGINT):
        signal.signal(sig, lambda *_: events.put(("stop",)))
    log.info("running%s", " (dry run: nothing is written to Firestore)" if args.dry_run else "")

    stopping = False
    try:
        while not stopping:
            # Take a burst of messages together (e.g. the retained ones replayed on connecting), so
            # their changes to the same document go out as one write.
            batch = []
            try:
                batch.append(events.get(timeout=5))
                while len(batch) < BURST_MAX:
                    batch.append(events.get(timeout=BURST_WAIT_S))
            except queue.Empty:
                pass
            now, writes = utcnow(), []
            for ev in batch:
                if ev[0] == "stop":
                    stopping = True
                elif ev[0] == "mqtt":
                    _, topic, payload, retained = ev
                    log.debug("%s%s %s", topic, " (retained)" if retained else "", payload[:200])
                    try:
                        writes += bridge.on_message(topic, payload, retained, now)
                    except ValueError as e:
                        log.warning("ignored message on %s: %s", topic, e)
                elif ev[0] == "refresh":
                    _, r_ts, r_cmd = ev
                    if bridge.wants_refresh(r_ts, r_cmd, now):
                        log.info("answering refresh request %s", r_ts)
                        writes += bridge.on_refresh(r_ts, now, lambda: system_info(services))
                    elif ((reboot := reboots and bridge.wants_reboot(r_ts, r_cmd, now))
                          or (shutdowns and bridge.wants_shutdown(r_ts, r_cmd, now))):
                        command, doing = ("reboot", "rebooting") if reboot else ("poweroff", "shutting down")
                        bridge.on_reboot(r_ts)
                        if args.dry_run:
                            log.info("dry run: would %s the hub (request %s)", command, r_ts)
                            continue
                        log.info("%s the hub (request %s)", doing, r_ts)
                        save_state(args.state, bridge)  # first, so this request is never acted on again
                        store.commit(writes)
                        writes = []
                        reboot_hub(command)  # systemd then stops the bridge (which saves and says "stopping")
                elif ev[0] == "alert_settings":
                    log.info("alert settings from the app: %s", ev[1])
                    writes += bridge.set_alert_settings(ev[1], now)

            mono = time.monotonic()
            alerts = bridge.take_alerts()
            if mono - last_tick >= TICK_S:
                net_writes, line = bridge.network(now, wifi_link(wifi), store.take_online())
                if line:
                    (log.warning if line.startswith("connection lost") else log.info)("%s", line)
                writes += net_writes
                writes += bridge.tick(now)
                last_tick = mono
                store.commit(writes)  # also retries anything that failed
                notifier.send(alerts, now)  # likewise
            else:
                if writes:
                    store.commit(writes)
                if alerts:
                    notifier.send(alerts, now)
            if mono - last_save >= SAVE_STATE_S:
                save_state(args.state, bridge)
                last_save = mono
            if mono - watched_at >= REWATCH_S:
                if store.reachable(uid):
                    for w in watches:
                        w.unsubscribe()
                    watches = [store.watch_refresh(uid, events), store.watch_alert_settings(uid, events)]
                    watched_at = mono
                else:  # keep the listeners we have (they reconnect by themselves) and try later
                    watched_at = mono - REWATCH_S + REWATCH_RETRY_S
            if (n := thread_count()) > THREAD_LIMIT:
                log.error("%d threads: exiting so systemd starts the bridge again", n)
                return 1
    finally:
        save_state(args.state, bridge)
        store.commit(bridge.stop(utcnow()))
        for w in watches:
            try:
                w.unsubscribe()
            except Exception as e:  # e.g. no threads left
                log.warning("couldn't close a Firestore listener: %s", e)
        client.loop_stop()
        client.disconnect()
        log.info("stopped")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
