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
import time
import tomllib
from datetime import datetime, timezone
from pathlib import Path

import paho.mqtt.client as mqtt

from bridge_core import Bridge, Write

log = logging.getLogger("sensor-bridge")

TOPICS = ["home/+/status", "home/+/info", "home/+/+/state", "home/+/+/status"]
TICK_S = 30  # write completed hours, spot stale sensors, retry failed writes
SAVE_STATE_S = 10 * 60  # save the hours in progress (also saved on stop)
REWATCH_S = 60 * 60  # renew the Firestore listener now and then, in case it has quietly died
BURST_WAIT_S = 0.2  # messages arriving this close together are handled (and written) together
BURST_MAX = 200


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
    return {"services": states, "stats": stats}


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
            log.info("wrote %s", names)
        except Exception as e:  # network trouble etc.: keep them and retry on the next tick
            log.warning("Firestore write failed (%s); will retry: %s", e, names)

    def watch_refresh(self, uid: str, events: queue.Queue):
        """Listens to sensorsRefreshRequest/<uid>, the document the app writes when it opens."""

        def on_snapshot(docs, changes, read_time):
            for doc in docs:
                if doc.exists:
                    d = doc.to_dict() or {}
                    events.put(("refresh", d.get("r_ts"), d.get("r_cmd")))

        return self.db.collection("sensorsRefreshRequest").document(uid).on_snapshot(on_snapshot)


def save_state(path: Path, bridge: Bridge) -> None:
    try:
        path.parent.mkdir(parents=True, exist_ok=True)
        tmp = path.with_suffix(".tmp")
        tmp.write_text(json.dumps(bridge.save_state()))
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

    now = utcnow()
    bridge = Bridge(uid, cfg.get("hub_id", "pi"), cfg.get("hub_name", "Raspberry Pi"), now,
                    cfg.get("devices", {}), cfg.get("locations", {}))
    store = Firestore(args.dry_run)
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

    watch = store.watch_refresh(uid, events)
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

            mono = time.monotonic()
            if mono - last_tick >= TICK_S:
                writes += bridge.tick(now)
                last_tick = mono
                store.commit(writes)  # also retries anything that failed
            elif writes:
                store.commit(writes)
            if mono - last_save >= SAVE_STATE_S:
                save_state(args.state, bridge)
                last_save = mono
            if mono - watched_at >= REWATCH_S:
                watch.unsubscribe()
                watch = store.watch_refresh(uid, events)
                watched_at = mono
    finally:
        save_state(args.state, bridge)
        store.commit(bridge.stop(utcnow()))
        watch.unsubscribe()
        client.loop_stop()
        client.disconnect()
        log.info("stopped")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
