"""Core of sensor-bridge: turns MQTT messages from the ESP32 sensor boards into Firestore writes.

There is no I/O here. The caller passes in each message with the current time and gets back the
Firestore writes to make, so the write rate can be tested without MQTT or Firestore.

MQTT topics (one board per room, one or more sensors per board):
  home/<board>/status          "online" or "offline" (the broker sends "offline" as the board's last will)
  home/<board>/info            JSON about the board: {"mac": ..., "ip": ..., "firmware": ...}
  home/<board>/<type>/state    JSON reading: {"temp_f": 66.04, "humidity": 41.0, ..., "rssi": -48, "uptime_s": 65}
  home/<board>/<type>/status   "ok" or "error: <reason>"

Firestore, under sensors/<uid>/:
  devices/<board>-<type>                           latest reading and status
  devices/<board>-<type>/hourly/<yyyyMMddHH, UTC>  min/avg/max of each reading over a completed hour
  hubs/<hub>                                       this Pi and the boards it serves

Write rate: a device document is written only when its status changes, when the app asks for a
refresh, or when an event reading changes (a door opening); an hourly document once per completed
hour; the hub document at start and stop, on a refresh, and when a board's status or info changes.
Readings in between are kept in memory.
"""
from __future__ import annotations

import json
import math
import re
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
from typing import Callable

STALE_AFTER = timedelta(minutes=10)  # no reading for this long while the board is online: "stale"
REFRESH_MAX_AGE_S = 15  # ignore refresh requests older than this (as the door service does)
# sensorsRefreshRequest r_cmd: 1 = status (what the app sends when it opens), 0 = refresh and notify.
REFRESH_CMDS = (0, 1)
# 3 = reboot the hub: the door service's job where there is one (the Pi 4), else the bridge's if its
# config says reboot = true (az-hub).
REBOOT_CMD = 3
# 4 = shut the hub down (the app's "Shut down the hub"): always the bridge's, unless its config says
# shutdown = false. It stays off until its power is cycled.
SHUTDOWN_CMD = 4
# Readings that are events rather than measurements: the device document is written whenever one
# changes (a door opening, the camera starting to record), not just on status changes and refreshes.
WRITE_ON_CHANGE = {"open", "recording"}
# Readings whose change over the last 3 hours goes in the device document as "trend" (the app's
# rising/falling pressure arrow). Each end is an average over 15 minutes, to smooth the noise.
TREND_KEYS = ("pressure_hpa", "temp_f")
TREND_SPAN = timedelta(hours=3)
TREND_WINDOW = timedelta(minutes=15)
TREND_MIN_SAMPLES = 5  # per window
# Each measurement's lowest and highest over this long go in the device document as "range" (the
# app's low/high line), worked out from the hourly min/max, so it covers 24 to 25 hours.
RANGE_SPAN = timedelta(hours=24)
# Temperature alerts: a notification when a sensor's temp_f goes above its high or below its low,
# and another when it's back to normal. The thresholds are the config's [alerts] (default 32 and
# 110 °F), or a device's own from the app (sensors/<uid>/alerts/<device>).
ALERT_KEY = "temp_f"
ALERT_DEFAULTS = {"low_f": 32.0, "high_f": 110.0}
ALERT_LIMITS = (-60.0, 200.0)  # thresholds outside this are ignored
# Back to normal only once this far back inside the threshold, so a reading hovering at it doesn't
# send alert after alert.
ALERT_HYSTERESIS_F = 3.0
ALERT_QUIET = timedelta(hours=1)  # at most one "too hot" (or "too cold") alert per sensor per hour
# The hub's own connection: what Wi-Fi was doing (sampled every tick) and whether Firestore writes
# went through. An outage is reported in the hub document (last_outage) once writes go through
# again, if it lasted at least OUTAGE_MIN; shorter ones are only logged.
OUTAGE_MIN = timedelta(minutes=2)
OUTAGE_CAUSES = {  # in the order the summary gives them
    "no_address": "on Wi-Fi{ssid} but no address from the router",
    "no_wifi": "not on Wi-Fi",
    "no_internet": "had an address but no internet",
    "hub_off": "the hub was off or the bridge wasn't running",
}
_NAME = re.compile(r"^[a-z0-9]+(-[a-z0-9]+)*$")
_META = {"rssi", "uptime_s", "ts"}  # fields of a state message that are not readings


@dataclass
class Write:
    """One Firestore document write. merge: False replaces the whole document; a list of field
    names replaces just those fields and keeps the rest (e.g. settings the app may add later)."""

    path: str
    data: dict
    merge: bool | list[str] = False


@dataclass
class Alert:
    """A notification for the phone. kind: "high", "low" or "normal" (back to normal)."""

    device: str
    kind: str
    title: str
    body: str
    created: datetime


def parse_topic(topic: str) -> tuple[str, str, str | None] | None:
    """('board_status' | 'board_info', board, None) or ('sensor_state' | 'sensor_status', board, type).
    None if the topic isn't one of ours or a name isn't lowercase letters, digits and hyphens."""
    parts = topic.split("/")
    if len(parts) == 3 and parts[0] == "home" and parts[2] in ("status", "info"):
        kind, board, typ = "board_" + parts[2], parts[1], None
    elif len(parts) == 4 and parts[0] == "home" and parts[3] in ("state", "status"):
        kind, board, typ = "sensor_" + parts[3], parts[1], parts[2]
    else:
        return None
    for name in (board, typ):
        if name is not None and (len(name) > 32 or not _NAME.match(name)):
            return None
    return kind, board, typ


def hour_start(t: datetime) -> datetime:
    return t.astimezone(timezone.utc).replace(minute=0, second=0, microsecond=0)


def hour_id(start: datetime) -> str:
    """Document id of an hourly summary: the UTC hour, so autumn's repeated local hour can't clash."""
    return start.strftime("%Y%m%d%H")


class Hour:
    """Running min/avg/max of each reading over one UTC hour."""

    def __init__(self, start: datetime):
        self.start = start
        self.samples = 0
        self.stats: dict[str, list] = {}  # name -> [min, max, total, count]

    def add(self, readings: dict[str, float]) -> None:
        self.samples += 1
        for name, value in readings.items():
            s = self.stats.get(name)
            if s is None:
                self.stats[name] = [value, value, value, 1]
            else:
                s[0], s[1], s[2], s[3] = min(s[0], value), max(s[1], value), s[2] + value, s[3] + 1

    def doc(self) -> dict:
        return {
            "start": self.start,
            "samples": self.samples,
            "stats": {
                name: {"min": round(s[0], 2), "avg": round(s[2] / s[3], 2), "max": round(s[1], 2)}
                for name, s in self.stats.items()
            },
        }

    def to_json(self) -> dict:
        return {"start": self.start.isoformat(), "samples": self.samples, "stats": self.stats}

    @classmethod
    def from_json(cls, d: dict) -> Hour:
        hour = cls(datetime.fromisoformat(d["start"]))
        hour.samples = int(d["samples"])
        hour.stats = {n: [float(s[0]), float(s[1]), float(s[2]), int(s[3])] for n, s in d["stats"].items()}
        return hour


@dataclass
class Board:
    id: str
    online: bool | None = None  # None until the board's status message arrives
    since: datetime | None = None  # when it last went online/offline (None if it was already so at start)
    info: dict = field(default_factory=dict)
    last_seen: datetime | None = None  # last live (not retained) message

    def doc(self) -> dict:
        return {"online": self.online, "since": self.since, "info": self.info, "last_seen": self.last_seen}


@dataclass
class Device:
    id: str
    board: str
    type: str
    name: str
    location: str
    icon: str | None = None  # icon name for the app, from the config
    readings: dict = field(default_factory=dict)
    # Event readings (WRITE_ON_CHANGE): reading -> (value, when it last changed, or None if unknown)
    changed: dict = field(default_factory=dict)
    reading_time: datetime | None = None  # when the latest reading was taken
    rssi: int | None = None
    last_live: datetime | None = None  # when the bridge last received a live (not retained) reading
    sensor_ok: bool = True  # from home/<board>/<type>/status
    sensor_detail: str = ""
    status: str | None = None  # as last written to Firestore
    status_detail: str = ""
    status_since: datetime | None = None
    hour: Hour | None = None
    history: list = field(default_factory=list)  # (time, {TREND_KEYS reading: value}), oldest first
    # Temperature alert: "normal", "high" or "low"; None until the first live temp_f reading (or the
    # state saved before a restart)
    alert: str | None = None
    alert_since: datetime | None = None
    alert_notified: bool = False  # whether the alert went out (if so, so does "back to normal")
    alert_last: dict = field(default_factory=dict)  # "high"/"low" -> when that alert last went out


class Bridge:
    def __init__(self, uid: str, hub_id: str, hub_name: str, started: datetime, devices: dict | None = None,
                 locations: dict | None = None, alerts: dict | None = None):
        self.base = f"sensors/{uid}"
        self.hub_id = hub_id
        self.hub_name = hub_name
        self.started = started
        self.overrides = devices or {}  # device id -> {"name", "location", "icon"} from the config
        self.locations = locations or {}  # location id -> {"name", "icon"} from the config
        self.boards: dict[str, Board] = {}
        self.devices: dict[str, Device] = {}
        self.pending_hours: dict[str, Hour] = {}  # restored from the state file, waiting for their device
        self.pending_changed: dict[str, dict] = {}  # likewise, the event readings' last changes
        self.pending_history: dict[str, list] = {}  # likewise, the recent readings for trends
        # device id -> start of a completed hour -> {measurement: [min, max]}, for the last 24 hours
        self.ranges: dict[str, dict[datetime, dict[str, list]]] = {}
        self.answered: int | float | None = None  # r_ts of the last refresh request answered
        # r_ts of the last reboot or shutdown request acted on: kept in the state file, so a request
        # is never acted on twice (no reboot loop, whatever the phone's clock says)
        self.rebooted: int | float | None = None
        # The alert thresholds: the config's [alerts] for every device, and devices' own from the app
        self.alert_defaults = _thresholds(alerts or {}) or dict(ALERT_DEFAULTS)
        self.alert_settings: dict[str, dict] = {}  # device id -> {"low_f", "high_f"}
        self.pending_alerts: dict[str, dict] = {}  # alert states restored from the state file
        self.alerts: list[Alert] = []  # notifications to send: see take_alerts
        # The hub's connection (see network): the outage in progress, if any, and the last sample
        self.outage: Outage | None = None
        self.net_seen: datetime | None = None

    # ----- events in, writes out

    def start(self, now: datetime, system: dict) -> list[Write]:
        """system: {"services": {...}, "stats": {...}}."""
        return [self._hub_write(now, boards=False, state="running", **system)]

    def stop(self, now: datetime) -> list[Write]:
        return [self._hub_write(now, boards=False, state="stopping")]

    def on_message(self, topic: str, payload: bytes, retained: bool, now: datetime) -> list[Write]:
        """Raises ValueError for a malformed message."""
        parsed = parse_topic(topic)
        if parsed is None:
            raise ValueError("not a sensor topic")
        kind, board_id, typ = parsed
        text = payload.decode("utf-8", "replace").strip()
        board = self.boards.setdefault(board_id, Board(board_id))
        writes: list[Write] = []

        if kind == "board_status":
            online = {"online": True, "offline": False}.get(text)
            if online is None:
                raise ValueError(f"status {text!r} is not online/offline")
            if not retained:
                board.last_seen = now
            if online != board.online:
                board.online, board.since = online, (None if retained else now)
                writes.append(self._hub_write(now))
                for d in self.devices.values():
                    if d.board == board_id:
                        writes += self._update_status(d, now)

        elif kind == "board_info":
            info = json.loads(text)
            if not isinstance(info, dict):
                raise ValueError("info is not a JSON object")
            if info != board.info:
                board.info = info
                writes.append(self._hub_write(now))

        elif kind == "sensor_status":
            d = self._device(board_id, typ)
            d.sensor_ok = text == "ok"
            d.sensor_detail = "" if d.sensor_ok else text.removeprefix("error:").strip()
            writes += self._update_status(d, now)

        else:  # sensor_state
            msg = json.loads(text)
            if not isinstance(msg, dict):
                raise ValueError("state is not a JSON object")
            readings = {
                k: float(v)
                for k, v in msg.items()
                if k not in _META and isinstance(v, (int, float)) and not isinstance(v, bool) and math.isfinite(v)
            }
            if not readings:
                raise ValueError("state has no readings")
            d = self._device(board_id, typ)
            changed = False
            for k, v in readings.items():
                if k not in WRITE_ON_CHANGE:
                    continue
                last = d.changed.get(k)
                if last is None:
                    d.changed[k] = (v, None)  # first sight: when it last changed is unknown
                elif last[0] != v:
                    # A retained message means it changed while the bridge wasn't listening: time unknown.
                    d.changed[k] = (v, None if retained else now)
                    changed = changed or not retained
            d.readings = readings
            ts = msg.get("ts")
            if isinstance(ts, (int, float)) and ts > 1.6e9:  # the board's own clock, once it has one
                d.reading_time = datetime.fromtimestamp(ts, timezone.utc)
            else:
                d.reading_time = None if retained else now  # a retained reading's age is unknown
            if isinstance(msg.get("rssi"), int):
                d.rssi = msg["rssi"]
            if not retained:  # a retained message is an old reading replayed by the broker
                d.last_live = board.last_seen = now
                writes += self._add_to_hour(d, readings, now)
                self._remember(d, readings, now)
                changed = self._check_alert(d, readings, now) or changed
            status_writes = self._update_status(d, now)
            if not status_writes and changed and not retained and d.status is not None:
                status_writes = [self._device_write(d, now)]  # e.g. the door opened, or too hot
            writes += status_writes

        return writes

    def tick(self, now: datetime) -> list[Write]:
        """Call every 30 s or so: writes completed hours and notices readings that have stopped."""
        writes: list[Write] = []
        start = hour_start(now)
        for dev_id in [i for i, h in self.pending_hours.items() if h.start < start]:
            writes += self._flush_hour(dev_id, self.pending_hours.pop(dev_id))
        for d in self.devices.values():
            if d.hour is not None and d.hour.start < start:
                writes += self._flush_hour(d.id, d.hour)
                d.hour = None
            writes += self._update_status(d, now)
        return writes

    def wants_refresh(self, r_ts, r_cmd, now: datetime) -> bool:
        """Whether a sensorsRefreshRequest document is a new refresh request to answer."""
        if r_cmd not in REFRESH_CMDS or isinstance(r_ts, bool) or not isinstance(r_ts, (int, float)):
            return False
        age = now.timestamp() - r_ts
        return -60 <= age <= REFRESH_MAX_AGE_S and r_ts != self.answered

    def wants_reboot(self, r_ts, r_cmd, now: datetime) -> bool:
        """Whether a sensorsRefreshRequest document is a new reboot request to act on (the caller checks
        that this hub reboots itself). Only the owner can send one (Firestore rules)."""
        return self._wants_power(r_ts, r_cmd, REBOOT_CMD, now)

    def wants_shutdown(self, r_ts, r_cmd, now: datetime) -> bool:
        """Whether a sensorsRefreshRequest document is a new shutdown request to act on (the caller
        checks that this hub shuts itself down). Only the owner can send one (Firestore rules)."""
        return self._wants_power(r_ts, r_cmd, SHUTDOWN_CMD, now)

    def _wants_power(self, r_ts, r_cmd, cmd: int, now: datetime) -> bool:
        if r_cmd != cmd or isinstance(r_ts, bool) or not isinstance(r_ts, (int, float)):
            return False
        age = now.timestamp() - r_ts
        return -60 <= age <= REFRESH_MAX_AGE_S and r_ts != self.rebooted

    def on_reboot(self, r_ts) -> None:
        """Notes a reboot or shutdown request as acted on; save the state before acting on it."""
        self.rebooted = r_ts

    def on_refresh(self, r_ts, now: datetime, system: Callable[[], dict]) -> list[Write]:
        """Answer a refresh request: the hub document echoes r_ts, so the app knows the bridge is
        alive, and every device document gets its latest reading."""
        self.answered = r_ts
        writes = [self._hub_write(now, answered=r_ts, state="running", **system())]
        for d in self.devices.values():
            status, detail = self._status(d, now)
            if status is None:
                continue  # just started and no live reading yet: leave Firestore as it is
            if status != d.status:
                d.status_since = now
            d.status, d.status_detail = status, detail
            writes.append(self._device_write(d, now))
        return writes

    def network(self, now: datetime, link: dict | None, online: bool | None) -> tuple[list[Write], str | None]:
        """Call every tick, before writing. link: the hub's Wi-Fi, {"ssid": ... or None, "ip": ... or
        None}, or None if it couldn't be read. online: whether the Firestore writes since the last
        tick went through (None if there were none). Returns the writes (the hub document's
        last_outage, once Wi-Fi is back) and a line for the log when an outage starts or ends."""
        kind = net_kind(link, online)
        since, self.net_seen = self.net_seen or now, now
        o = self.outage
        if kind != "ok":
            if o is None:
                self.outage = Outage(start=since)
                self.outage.add(kind, now - since, link)
                return [], f"connection lost: {OUTAGE_CAUSES[kind].format(ssid=ssid_part(link))}"
            o.add(kind, now - since, link)
            o.end, o.reported = None, False
            return [], None
        if o is None:
            return [], None
        if o.end is None:
            o.end = now
            if online is not True and o.length() >= OUTAGE_MIN:
                # Wi-Fi looks fine again: write the report, which shows whether the internet is too
                o.reported = True
                return [self._outage_write(now, o, link)], None
        # Writes go through again (or there was nothing to write and Wi-Fi is fine)
        self.outage = None
        line = f"back online after {fmt_duration(o.length())}: {o.summary()}"
        if o.reported or o.length() < OUTAGE_MIN:
            return [], line
        return [self._outage_write(now, o, link)], line

    def set_alert_settings(self, settings: dict[str, dict], now: datetime) -> list[Write]:
        """The devices' own thresholds, from the app: device id -> {"low_f": 40, "high_f": 95}. Replaces
        the previous ones; a device left out (or with unusable numbers) goes back to the defaults. The
        new thresholds apply at once, to the latest reading (so the alert state the device document
        shows always fits its thresholds), and the device documents show them straight away."""
        valid = {}
        for dev_id, s in settings.items():
            t = _thresholds(s if isinstance(s, dict) else {})
            if t is not None:
                valid[dev_id] = t
        changed = [d for d in self.devices.values()
                   if ALERT_KEY in d.readings and d.status is not None
                   and valid.get(d.id) != self.alert_settings.get(d.id)]
        self.alert_settings = valid
        for d in changed:
            if d.last_live is not None:  # only a live reading: a retained one may be old
                self._check_alert(d, d.readings, now)
        return [self._device_write(d, now) for d in changed]

    def take_alerts(self) -> list[Alert]:
        """The notifications to send since the last call."""
        alerts, self.alerts = self.alerts, []
        return alerts

    # ----- state kept across restarts (the Pi reboots daily at 07:05)

    def save_state(self, now: datetime | None = None) -> dict:
        hours = {i: h.to_json() for i, h in self.pending_hours.items()}
        hours.update({d.id: d.hour.to_json() for d in self.devices.values() if d.hour is not None})
        changed = dict(self.pending_changed)
        changed.update({d.id: d.changed for d in self.devices.values() if d.changed})
        changed_json = {
            dev_id: {k: [v, t.isoformat() if t else None] for k, (v, t) in c.items()}
            for dev_id, c in changed.items()
        }
        history = dict(self.pending_history)
        history.update({d.id: d.history for d in self.devices.values() if d.history})
        history_json = {dev_id: [[t.isoformat(), s] for t, s in h] for dev_id, h in history.items()}
        ranges_json = {dev_id: {t.isoformat(): s for t, s in r.items()} for dev_id, r in self.ranges.items()}
        alerts = dict(self.pending_alerts)
        alerts.update({
            d.id: {
                "state": d.alert,
                "since": d.alert_since.isoformat() if d.alert_since else None,
                "notified": d.alert_notified,
                "last": {k: t.isoformat() for k, t in d.alert_last.items()},
            }
            for d in self.devices.values() if d.alert is not None
        })
        return {"version": 1, "hours": hours, "changed": changed_json, "history": history_json,
                "ranges": ranges_json, "alerts": alerts, "rebooted": self.rebooted,
                "saved_at": now.isoformat() if now else None,
                "outage": self.outage.to_json() if self.outage else None}

    def load_state(self, state: dict, now: datetime) -> list[Write]:
        """Restores hours in progress (an hour that ended while the bridge was stopped is written now),
        when the event readings last changed, and the recent readings for trends and ranges."""
        writes: list[Write] = []
        start = hour_start(now)
        first = hour_start(now - RANGE_SPAN)
        for dev_id, saved in state.get("ranges", {}).items():  # before the hours, which add to it
            hours = {datetime.fromisoformat(t): {k: [float(lo), float(hi)] for k, (lo, hi) in s.items()}
                     for t, s in saved.items()}
            self.ranges[dev_id] = {t: s for t, s in hours.items() if t >= first}
        for dev_id, saved in state.get("hours", {}).items():
            hour = Hour.from_json(saved)
            if hour.start < start:
                writes += self._flush_hour(dev_id, hour)
            else:
                self.pending_hours[dev_id] = hour
        for dev_id, saved in state.get("changed", {}).items():
            self.pending_changed[dev_id] = {
                k: (float(v), datetime.fromisoformat(t) if t else None) for k, (v, t) in saved.items()
            }
        keep_from = now - TREND_SPAN - TREND_WINDOW
        for dev_id, saved in state.get("history", {}).items():
            samples = [(datetime.fromisoformat(t), {k: float(v) for k, v in s.items()}) for t, s in saved]
            self.pending_history[dev_id] = [(t, s) for t, s in samples if t >= keep_from]
        for dev_id, saved in state.get("alerts", {}).items():
            if saved.get("state") in ("normal", "high", "low"):
                self.pending_alerts[dev_id] = saved
        rebooted = state.get("rebooted")
        if isinstance(rebooted, (int, float)) and not isinstance(rebooted, bool):
            self.rebooted = rebooted
        # An outage that was going on when the bridge stopped, and the time it wasn't running (the
        # hub off, or rebooting): both go in the next outage report.
        o = Outage.from_json(state["outage"]) if state.get("outage") else None
        if state.get("saved_at"):
            saved_at = datetime.fromisoformat(state["saved_at"])
            gap = now - saved_at
            if gap >= OUTAGE_MIN or (o is not None and gap > timedelta()):
                o = o or Outage(start=saved_at)
                o.add("hub_off", gap, None)
        self.outage, self.net_seen = o, now
        return writes

    # ----- internals

    def _device(self, board_id: str, typ: str) -> Device:
        dev_id = f"{board_id}-{typ}"
        d = self.devices.get(dev_id)
        if d is None:
            o = self.overrides.get(dev_id, {})
            d = Device(
                dev_id,
                board_id,
                typ,
                name=o.get("name") or f"{board_id.replace('-', ' ').capitalize()} {typ.replace('-', ' ')}",
                location=o.get("location") or board_id,
                icon=o.get("icon"),
            )
            d.hour = self.pending_hours.pop(dev_id, None)
            d.changed = self.pending_changed.pop(dev_id, {})
            d.history = self.pending_history.pop(dev_id, [])
            saved = self.pending_alerts.pop(dev_id, None)
            if saved is not None:
                d.alert = saved["state"]
                d.alert_since = datetime.fromisoformat(saved["since"]) if saved.get("since") else None
                d.alert_notified = bool(saved.get("notified"))
                d.alert_last = {k: datetime.fromisoformat(t) for k, t in saved.get("last", {}).items()}
            self.devices[dev_id] = d
        return d

    def _thresholds_of(self, dev_id: str) -> dict:
        return self.alert_settings.get(dev_id) or self.alert_defaults

    def _place_name(self, location: str) -> str:
        return self.locations.get(location, {}).get("name") or location.replace("-", " ").capitalize()

    def _check_alert(self, d: Device, readings: dict, now: datetime) -> bool:
        """Compares a live reading with the device's thresholds and queues a notification when it goes
        too hot or too cold, or comes back. The first reading only notes where it is: no notification
        at startup (the state saved before a restart carries on instead). True if the state changed."""
        value = readings.get(ALERT_KEY)
        if value is None:
            return False
        t = self._thresholds_of(d.id)
        low, high = t["low_f"], t["high_f"]
        beyond = "high" if value >= high else "low" if value <= low else None
        if beyond is not None:
            new = beyond
        elif d.alert == "high" and value > high - ALERT_HYSTERESIS_F:
            new = "high"  # not far enough back yet
        elif d.alert == "low" and value < low + ALERT_HYSTERESIS_F:
            new = "low"
        else:
            new = "normal"
        if d.alert is None:
            d.alert, d.alert_since = new, now
            return False
        if new == d.alert:
            return False

        was = d.alert
        d.alert, d.alert_since = new, now
        place, temp = self._place_name(d.location), f"{value:.0f}°F"
        if new in ("high", "low"):
            last = d.alert_last.get(new)
            d.alert_notified = last is None or now - last >= ALERT_QUIET
            if d.alert_notified:
                d.alert_last[new] = now
                if new == "high":
                    title, body = f"{place} too hot: {temp}", f"{d.name}: above your {high:g}°F alert"
                else:
                    title, body = f"{place} too cold: {temp}", f"{d.name}: below your {low:g}°F alert"
                self.alerts.append(Alert(d.id, new, title, body, now))
        elif d.alert_notified:
            d.alert_notified = False
            limit = f"below {high:g}°F" if was == "high" else f"above {low:g}°F"
            self.alerts.append(Alert(d.id, "normal", f"{place} back to normal: {temp}",
                                     f"{d.name}: back {limit}", now))
        return True

    def _status(self, d: Device, now: datetime) -> tuple[str | None, str]:
        board = self.boards.get(d.board)
        if board is not None and board.online is False:
            return "board_offline", f"board '{d.board}' is offline"
        if not d.sensor_ok:
            return "sensor_error", d.sensor_detail
        if now - (d.last_live or self.started) > STALE_AFTER:
            return "stale", f"no reading for over {int(STALE_AFTER.total_seconds() // 60)} minutes"
        if d.last_live is None:
            return None, ""  # just started: wait for a live reading or the stale timeout
        return "ok", ""

    def _update_status(self, d: Device, now: datetime) -> list[Write]:
        status, detail = self._status(d, now)
        if status is None or status == d.status:
            return []
        d.status, d.status_detail, d.status_since = status, detail, now
        return [self._device_write(d, now)]

    def _add_to_hour(self, d: Device, readings: dict, now: datetime) -> list[Write]:
        writes: list[Write] = []
        start = hour_start(now)
        if d.hour is not None and d.hour.start != start:
            writes += self._flush_hour(d.id, d.hour)
            d.hour = None
        if d.hour is None:
            d.hour = Hour(start)
        d.hour.add(readings)
        return writes

    def _remember(self, d: Device, readings: dict, now: datetime) -> None:
        """Keeps the last 3¼ hours of the TREND_KEYS readings, for _trend."""
        sample = {k: readings[k] for k in TREND_KEYS if k in readings}
        if sample:
            d.history.append((now, sample))
        keep_from = now - TREND_SPAN - TREND_WINDOW
        while d.history and d.history[0][0] < keep_from:
            d.history.pop(0)

    def _trend(self, d: Device, now: datetime) -> dict:
        """Each TREND_KEYS reading's change over the last 3 hours: the average of the last 15
        minutes minus the average of the same 15 minutes 3 hours before. Left out until there's
        enough history (so for the first 3 hours after a sensor starts reporting)."""
        trend = {}
        for key in TREND_KEYS:
            recent = [s[key] for t, s in d.history if key in s and now - TREND_WINDOW <= t <= now]
            past = [s[key] for t, s in d.history
                    if key in s and now - TREND_SPAN - TREND_WINDOW <= t <= now - TREND_SPAN]
            if len(recent) >= TREND_MIN_SAMPLES and len(past) >= TREND_MIN_SAMPLES:
                trend[key] = round(sum(recent) / len(recent) - sum(past) / len(past), 2)
        return trend

    def _flush_hour(self, dev_id: str, hour: Hour) -> list[Write]:
        if hour.samples == 0:
            return []
        ranges = self.ranges.setdefault(dev_id, {})
        ranges[hour.start] = _lows_highs(hour)
        for t in [t for t in ranges if t < hour.start - RANGE_SPAN]:
            del ranges[t]
        return [Write(f"{self.base}/devices/{dev_id}/hourly/{hour_id(hour.start)}", hour.doc())]

    def _range(self, d: Device, now: datetime) -> tuple[dict, datetime | None]:
        """Each measurement's lowest and highest over the last 24 hours, from the completed hours and
        the hour in progress, and the start of the first hour that covers (later than 24 hours ago
        while the bridge has been keeping them for less than that)."""
        first = hour_start(now - RANGE_SPAN)
        hours = {t: s for t, s in self.ranges.get(d.id, {}).items() if t >= first}
        if d.hour is not None and d.hour.start >= first:
            hours[d.hour.start] = _lows_highs(d.hour)
        lows_highs: dict[str, list] = {}
        for stats in hours.values():
            for k, (lo, hi) in stats.items():
                r = lows_highs.get(k)
                lows_highs[k] = [lo, hi] if r is None else [min(r[0], lo), max(r[1], hi)]
        rng = {k: {"min": round(lo, 2), "max": round(hi, 2)} for k, (lo, hi) in lows_highs.items()}
        return rng, min(hours, default=None)

    def _device_write(self, d: Device, now: datetime) -> Write:
        rng, rng_since = self._range(d, now)
        data = {
            "name": d.name,
            "location": d.location,
            "type": d.type,
            "board": d.board,
            "hub": self.hub_id,
            "online": d.status == "ok",
            "status": d.status,
            "status_detail": d.status_detail,
            "status_since": d.status_since,
            "readings": d.readings,
            "reading_time": d.reading_time,
            "changed": {k: t for k, (v, t) in d.changed.items()},  # e.g. when the door last opened/closed
            "trend": self._trend(d, now),  # e.g. {"pressure_hpa": -1.8}: change over the last 3 hours
            "range": rng,  # e.g. {"temp_f": {"min": 58.1, "max": 67.9}}: over the last 24 hours
            "range_since": rng_since,  # when the hours "range" covers start
            "rssi": d.rssi,
            "icon": d.icon,
            # e.g. {"state": "high", "since": ..., "low_f": 32, "high_f": 110}; None without a temperature
            "alert": self._alert_doc(d),
            "updated": now,
        }
        return Write(f"{self.base}/devices/{d.id}", data, merge=sorted(data))

    def _alert_doc(self, d: Device) -> dict | None:
        if ALERT_KEY not in d.readings:
            return None
        t = self._thresholds_of(d.id)
        return {"state": d.alert or "normal", "since": d.alert_since, "low_f": t["low_f"], "high_f": t["high_f"],
                "custom": d.id in self.alert_settings}

    def _locations_doc(self) -> dict:
        """Friendly name and icon of every location, from the config or made up from its id."""
        ids = set(self.locations) | {d.location for d in self.devices.values()}
        return {
            i: {
                "name": self.locations.get(i, {}).get("name") or i.replace("-", " ").capitalize(),
                "icon": self.locations.get(i, {}).get("icon"),
            }
            for i in sorted(ids)
        }

    def _outage_write(self, now: datetime, o: Outage, link: dict | None) -> Write:
        return self._hub_write(now, boards=False, last_outage=o.doc(), network=link_doc(link))

    def _hub_write(self, now: datetime, boards: bool = True, **extra) -> Write:
        data = {"name": self.hub_name, "started": self.started, "last_seen": now,
                "locations": self._locations_doc(), **extra}
        if boards:  # left out at start, so the last known boards stay until their messages arrive
            data["boards"] = {b.id: b.doc() for b in self.boards.values()}
        return Write(f"{self.base}/hubs/{self.hub_id}", data, merge=sorted(data))


def net_kind(link: dict | None, online: bool | None) -> str:
    """What the connection is doing: "ok", or one of OUTAGE_CAUSES."""
    if link is not None:
        if not link.get("ssid"):
            return "no_wifi"
        if not link.get("ip"):
            return "no_address"
    return "no_internet" if online is False else "ok"


def ssid_part(link: dict | None) -> str:
    return f" ({link['ssid']})" if link and link.get("ssid") else ""


def link_doc(link: dict | None) -> dict:
    return {"ssid": (link or {}).get("ssid"), "ip": (link or {}).get("ip")}


def fmt_duration(t: timedelta) -> str:
    """"29 h 5 min", "45 min", "under a minute"."""
    minutes = int(t.total_seconds() // 60)
    if minutes < 1:
        return "under a minute"
    h, m = divmod(minutes, 60)
    return f"{h} h {m} min" if h else f"{m} min"


@dataclass
class Outage:
    """A time the hub couldn't reach Firestore, with how long each cause lasted."""

    start: datetime
    end: datetime | None = None  # set when Wi-Fi is back; None while it lasts
    times: dict = field(default_factory=dict)  # cause (OUTAGE_CAUSES) -> timedelta
    ssid: str | None = None  # the Wi-Fi it was on, if any
    reported: bool = False  # the report has been written once Wi-Fi was back

    def add(self, kind: str, span: timedelta, link: dict | None) -> None:
        self.times[kind] = self.times.get(kind, timedelta()) + max(span, timedelta())
        if link and link.get("ssid"):
            self.ssid = link["ssid"]

    def length(self) -> timedelta:
        return (self.end or self.start) - self.start

    def summary(self) -> str:
        ssid = f" ({self.ssid})" if self.ssid else ""
        parts = [f"{OUTAGE_CAUSES[k].format(ssid=ssid)} for {fmt_duration(self.times[k])}"
                 for k in OUTAGE_CAUSES if self.times.get(k, timedelta()) > timedelta()]
        return "; ".join(parts) or "no details"

    def doc(self) -> dict:
        return {"start": self.start, "end": self.end, "minutes": int(self.length().total_seconds() // 60),
                "ssid": self.ssid, "summary": self.summary(),
                "causes": {k: int(t.total_seconds() // 60) for k, t in self.times.items()}}

    def to_json(self) -> dict:
        return {"start": self.start.isoformat(), "ssid": self.ssid,
                "times": {k: t.total_seconds() for k, t in self.times.items()}}

    @classmethod
    def from_json(cls, d: dict) -> Outage:
        return cls(start=datetime.fromisoformat(d["start"]), ssid=d.get("ssid"),
                   times={k: timedelta(seconds=float(v)) for k, v in d.get("times", {}).items() if k in OUTAGE_CAUSES})


def _thresholds(s: dict) -> dict | None:
    """{"low_f", "high_f"} as floats, or None unless both are numbers within ALERT_LIMITS, low < high."""
    low, high = s.get("low_f"), s.get("high_f")
    for v in (low, high):
        if isinstance(v, bool) or not isinstance(v, (int, float)) or not math.isfinite(v) \
                or not ALERT_LIMITS[0] <= v <= ALERT_LIMITS[1]:
            return None
    return {"low_f": float(low), "high_f": float(high)} if low < high else None


def _lows_highs(hour: Hour) -> dict[str, list]:
    """An hour's min and max of each measurement (not of event readings such as a door's open)."""
    return {k: [s[0], s[1]] for k, s in hour.stats.items() if k not in WRITE_ON_CHANGE}
