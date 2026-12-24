"""Tests for bridge_core, above all the Firestore write rate. Run: python -m unittest -v"""
import json
import unittest
from datetime import datetime, timedelta, timezone

from bridge_core import STALE_AFTER, Bridge, parse_topic

T0 = datetime(2026, 12, 15, 9, 0, 30, tzinfo=timezone.utc)
SYSTEM = {"services": {"mosquitto": "active"}, "stats": {"uptime_s": 1}}


def reading(temp_f=66.0, humidity=41.0, **extra):
    msg = {"temp_c": round((temp_f - 32) * 5 / 9, 2), "temp_f": temp_f, "humidity": humidity,
           "pressure_hpa": 949.9, "rssi": -48, "uptime_s": 65, **extra}
    return json.dumps(msg)


def short(writes):
    """Write paths without the sensors/<uid>/ prefix."""
    return [w.path.split("/", 2)[2] for w in writes]


class ParseTopic(unittest.TestCase):
    def test_ours(self):
        self.assertEqual(parse_topic("home/basement/status"), ("board_status", "basement", None))
        self.assertEqual(parse_topic("home/basement/info"), ("board_info", "basement", None))
        self.assertEqual(parse_topic("home/basement/climate/state"), ("sensor_state", "basement", "climate"))
        self.assertEqual(parse_topic("home/basement-sump/water-flow/status"),
                         ("sensor_status", "basement-sump", "water-flow"))

    def test_not_ours(self):
        for topic in ["home/basement/state",  # the old firmware's topic
                      "home/Basement/climate/state", "home/basement/climate/other", "away/basement/status",
                      "home//climate/state", "home/a_b/climate/state", "home/-a/climate/state",
                      "home/basement/climate/state/x", "home/" + "x" * 33 + "/status"]:
            self.assertIsNone(parse_topic(topic), topic)


class BridgeTest(unittest.TestCase):
    def setUp(self):
        self.b = Bridge("uid1", "pi", "Raspberry Pi", T0)

    def feed(self, topic, payload, now, retained=False):
        return self.b.on_message(topic, payload.encode(), retained, now)

    def doc(self, writes, path):
        found = [w for w in writes if w.path == f"sensors/uid1/{path}"]
        self.assertEqual(len(found), 1, f"expected one write to {path}, got {short(writes)}")
        return found[0].data

    def online_with_reading(self, now=T0):
        writes = self.feed("home/basement/status", "online", now, retained=True)
        writes += self.feed("home/basement/climate/state", reading(), now)
        return writes


class WriteRate(BridgeTest):
    def test_three_hours_of_readings_every_minute(self):
        writes = self.b.start(T0, SYSTEM)
        writes += self.feed("home/basement/info", '{"mac": "aa"}', T0, retained=True)
        writes += self.feed("home/basement/status", "online", T0, retained=True)
        writes += self.feed("home/basement/climate/status", "ok", T0, retained=True)
        writes += self.feed("home/basement/climate/state", reading(70), T0, retained=True)
        for i in range(180):
            now = T0 + timedelta(minutes=i, seconds=5)  # 09:00:35 .. 11:59:35
            writes += self.feed("home/basement/climate/state", reading(66 + i % 3), now)
            writes += self.b.tick(now + timedelta(seconds=30))
        paths = short(writes)
        self.assertEqual(paths.count("hubs/pi"), 3)  # start, board info, board online
        self.assertEqual(paths.count("devices/basement-climate"), 1)  # status became "ok", once
        self.assertEqual([p for p in paths if "/hourly/" in p], [
            "devices/basement-climate/hourly/2026121509",
            "devices/basement-climate/hourly/2026121510",
            "devices/basement-climate/hourly/2026121511",
        ])
        self.assertEqual(len(writes), 7)

        hour = self.doc(writes, "devices/basement-climate/hourly/2026121509")
        self.assertEqual(hour["samples"], 60)  # the retained 70 °F replay is not counted
        self.assertEqual(hour["start"], datetime(2026, 12, 15, 9, tzinfo=timezone.utc))
        self.assertEqual(hour["stats"]["temp_f"], {"min": 66.0, "avg": 67.0, "max": 68.0})
        self.assertNotIn("rssi", hour["stats"])
        self.assertNotIn("uptime_s", hour["stats"])

    def test_nothing_written_for_a_retained_reading_alone(self):
        writes = self.feed("home/basement/status", "online", T0, retained=True)
        writes += self.feed("home/basement/climate/state", reading(), T0, retained=True)
        writes += self.b.tick(T0 + timedelta(minutes=5))
        self.assertEqual(short(writes), ["hubs/pi"])  # board online; the device waits for a live reading

    def test_start_leaves_the_boards_alone(self):
        data = self.b.start(T0, SYSTEM)[0].data
        self.assertNotIn("boards", data)
        self.assertEqual(data["state"], "running")
        self.assertEqual(data["services"], {"mosquitto": "active"})


class Status(BridgeTest):
    def test_device_document(self):
        self.b.overrides = {"basement-climate": {"name": "Basement"}}
        d = self.doc(self.online_with_reading(), "devices/basement-climate")
        self.assertEqual(d["name"], "Basement")
        self.assertEqual(d["location"], "basement")
        self.assertEqual((d["type"], d["board"], d["hub"]), ("climate", "basement", "pi"))
        self.assertEqual((d["online"], d["status"]), (True, "ok"))
        self.assertEqual(d["readings"], {"temp_c": 18.89, "temp_f": 66.0, "humidity": 41.0, "pressure_hpa": 949.9})
        self.assertEqual(d["rssi"], -48)
        self.assertEqual(d["reading_time"], T0)

    def test_default_name(self):
        writes = self.feed("home/basement-sump/water-flow/state", '{"flow_lpm": 0}', T0)
        d = self.doc(writes, "devices/basement-sump-water-flow")
        self.assertEqual((d["name"], d["icon"], d["changed"]), ("Basement sump water flow", None, {}))

    def test_name_icon_and_location_from_the_config(self):
        self.b.overrides = {"garage-door": {"name": "Door", "icon": "garage", "location": "garage"}}
        d = self.doc(self.feed("home/garage/door/state", '{"open": 0}', T0), "devices/garage-door")
        self.assertEqual((d["name"], d["icon"], d["location"]), ("Door", "garage", "garage"))

    def test_locations_in_the_hub_document(self):
        b = Bridge("uid1", "pi", "Raspberry Pi", T0, locations={"garage": {"name": "The garage", "icon": "garage"}})
        self.assertEqual(b.start(T0, SYSTEM)[0].data["locations"], {"garage": {"name": "The garage", "icon": "garage"}})
        writes = b.on_message("home/basement-sump/status", b"online", False, T0)
        writes += b.on_message("home/basement-sump/water-flow/state", b'{"flow_lpm": 0}', False, T0)
        writes += b.on_refresh(int(T0.timestamp()), T0, lambda: SYSTEM)
        self.assertEqual(self.doc(writes[-2:], "hubs/pi")["locations"], {
            "basement-sump": {"name": "Basement sump", "icon": None},  # a device's location, not in the config
            "garage": {"name": "The garage", "icon": "garage"},
        })

    def test_board_time_is_used_when_sent(self):
        writes = self.feed("home/basement/climate/state", reading(ts=1_797_000_000), T0)
        self.assertEqual(self.doc(writes, "devices/basement-climate")["reading_time"],
                         datetime.fromtimestamp(1_797_000_000, timezone.utc))

    def test_stale_then_back(self):
        self.online_with_reading()
        self.assertEqual(self.b.tick(T0 + STALE_AFTER), [])
        writes = self.b.tick(T0 + STALE_AFTER + timedelta(seconds=30))
        d = self.doc(writes, "devices/basement-climate")
        self.assertEqual((d["online"], d["status"]), (False, "stale"))
        self.assertEqual(self.b.tick(T0 + STALE_AFTER + timedelta(minutes=5)), [])  # once, not every tick
        d = self.doc(self.feed("home/basement/climate/state", reading(), T0 + timedelta(minutes=20)),
                     "devices/basement-climate")
        self.assertEqual(d["status"], "ok")

    def test_stale_when_no_live_reading_after_start(self):
        self.feed("home/basement/climate/state", reading(), T0, retained=True)
        d = self.doc(self.b.tick(T0 + STALE_AFTER + timedelta(seconds=30)), "devices/basement-climate")
        self.assertEqual(d["status"], "stale")

    def test_board_offline_and_back(self):
        self.online_with_reading()
        writes = self.feed("home/basement/status", "offline", T0 + timedelta(minutes=1))
        self.assertEqual(sorted(short(writes)), ["devices/basement-climate", "hubs/pi"])
        self.assertEqual(self.doc(writes, "devices/basement-climate")["status"], "board_offline")
        board = self.doc(writes, "hubs/pi")["boards"]["basement"]
        self.assertEqual((board["online"], board["since"]), (False, T0 + timedelta(minutes=1)))
        writes = self.feed("home/basement/status", "online", T0 + timedelta(minutes=2))
        writes += self.feed("home/basement/climate/state", reading(), T0 + timedelta(minutes=2))
        self.assertEqual(self.doc(writes, "devices/basement-climate")["status"], "ok")

    def test_sensor_error(self):
        self.online_with_reading()
        d = self.doc(self.feed("home/basement/climate/status", "error: BME280 not found", T0),
                     "devices/basement-climate")
        self.assertEqual((d["online"], d["status"], d["status_detail"]), (False, "sensor_error", "BME280 not found"))

    def test_board_info_written_only_when_it_changes(self):
        self.assertEqual(len(self.feed("home/basement/info", '{"mac": "aa"}', T0)), 1)
        self.assertEqual(self.feed("home/basement/info", '{"mac": "aa"}', T0), [])
        self.assertEqual(len(self.feed("home/basement/info", '{"mac": "bb"}', T0)), 1)  # board replaced

    def test_bad_messages(self):
        for topic, payload in [("home/basement/climate/state", "not json"),
                               ("home/basement/climate/state", "[1, 2]"),
                               ("home/basement/climate/state", '{"rssi": -40, "ok": true}'),
                               ("home/basement/status", "maybe"),
                               ("home/basement/info", '"text"'),
                               ("home/basement/state", reading())]:
            with self.assertRaises(ValueError, msg=f"{topic} {payload}"):
                self.feed(topic, payload, T0)


class Door(BridgeTest):
    def door(self, open_, now, retained=False):
        return self.feed("home/garage/door/state", f'{{"open": {open_}}}', now, retained)

    def test_written_on_every_change_and_only_then(self):
        writes = self.feed("home/garage/status", "online", T0, retained=True)
        writes += self.door(0, T0)
        self.assertEqual(short(writes), ["hubs/pi", "devices/garage-door"])  # first live reading: status ok
        for i in range(1, 5):  # once a minute, unchanged
            self.assertEqual(self.door(0, T0 + timedelta(minutes=i)), [])
        d = self.doc(self.door(1, T0 + timedelta(minutes=5, seconds=3)), "devices/garage-door")  # opened
        self.assertEqual((d["readings"], d["status"], d["online"]), ({"open": 1.0}, "ok", True))
        self.assertEqual(self.door(1, T0 + timedelta(minutes=6)), [])
        self.assertEqual(len(self.door(0, T0 + timedelta(minutes=6, seconds=20))), 1)  # closed

    def test_a_replayed_retained_message_is_not_a_change(self):
        self.door(0, T0)
        self.assertEqual(self.door(1, T0 + timedelta(minutes=1), retained=True), [])

    def test_hourly_average_is_the_fraction_open(self):
        for i in range(60):
            self.door(1 if 20 <= i < 35 else 0, T0 + timedelta(minutes=i))
        hour = self.doc(self.b.tick(T0 + timedelta(hours=1)), "devices/garage-door/hourly/2026121509")
        self.assertEqual(hour["stats"]["open"], {"min": 0.0, "avg": 0.25, "max": 1.0})

    def test_when_it_last_changed(self):
        d = self.doc(self.door(0, T0), "devices/garage-door")
        self.assertEqual(d["changed"], {"open": None})  # first sight: unknown
        opened = T0 + timedelta(minutes=5)
        self.assertEqual(self.doc(self.door(1, opened), "devices/garage-door")["changed"], {"open": opened})
        d = self.doc(self.b.on_refresh(int(T0.timestamp()) + 600, T0 + timedelta(minutes=10), lambda: SYSTEM),
                     "devices/garage-door")
        self.assertEqual(d["changed"], {"open": opened})  # unchanged by the readings in between

    def test_last_change_survives_a_restart(self):
        opened = T0 + timedelta(minutes=5)
        self.door(0, T0)
        self.door(1, opened)
        state = json.loads(json.dumps(self.b.save_state()))
        later = Bridge("uid1", "pi", "Raspberry Pi", T0 + timedelta(hours=2))
        later.load_state(state, T0 + timedelta(hours=2))
        # the broker replays the retained state: still open, so still "since" the saved time
        later.on_message("home/garage/door/state", b'{"open": 1}', True, T0 + timedelta(hours=2))
        writes = later.on_message("home/garage/door/state", b'{"open": 1}', False, T0 + timedelta(hours=2, minutes=1))
        self.assertEqual(self.doc(writes, "devices/garage-door")["changed"], {"open": opened})

    def test_changed_while_the_bridge_was_stopped(self):
        self.door(1, T0)
        later = Bridge("uid1", "pi", "Raspberry Pi", T0 + timedelta(hours=2))
        later.load_state(json.loads(json.dumps(self.b.save_state())), T0 + timedelta(hours=2))
        later.on_message("home/garage/door/state", b'{"open": 0}', True, T0 + timedelta(hours=2))  # closed meanwhile
        writes = later.on_message("home/garage/door/state", b'{"open": 0}', False, T0 + timedelta(hours=2, minutes=1))
        self.assertEqual(self.doc(writes, "devices/garage-door")["changed"], {"open": None})  # when: unknown

    def test_camera_recording_is_written_when_it_starts_and_stops(self):
        cam = "home/garage/cam/state"
        self.assertEqual(short(self.feed(cam, '{"recording": 0}', T0)), ["devices/garage-cam"])  # status ok
        self.assertEqual(self.feed(cam, '{"recording": 0}', T0 + timedelta(minutes=1)), [])
        d = self.doc(self.feed(cam, '{"recording": 1}', T0 + timedelta(minutes=2)), "devices/garage-cam")
        self.assertEqual(d["readings"], {"recording": 1.0})
        self.assertEqual(len(self.feed(cam, '{"recording": 0}', T0 + timedelta(minutes=2, seconds=12))), 1)

    def test_temperature_changes_are_not_written(self):
        self.online_with_reading()
        self.assertEqual(self.feed("home/basement/climate/state", reading(70), T0 + timedelta(minutes=1)), [])


class Trend(BridgeTest):
    def climb(self, bridge, minutes, start=T0, first=0):
        """A reading a minute; pressure rises 0.01 hPa a minute (1.8 hPa in 3 hours)."""
        for i in range(first, first + minutes):
            msg = json.dumps({"temp_f": 66.0, "humidity": 40.0, "pressure_hpa": round(950 + 0.01 * i, 2)})
            bridge.on_message("home/garage/climate/state", msg.encode(), False, start + timedelta(minutes=i))

    def device_doc(self, bridge, now):
        writes = bridge.on_refresh(int(now.timestamp()), now, lambda: SYSTEM)
        return self.doc(writes, "devices/garage-climate")

    def test_three_hour_change(self):
        self.climb(self.b, 200)
        d = self.device_doc(self.b, T0 + timedelta(minutes=199))
        self.assertEqual(d["trend"], {"pressure_hpa": 1.8, "temp_f": 0.0})

    def test_nothing_until_there_are_three_hours(self):
        self.climb(self.b, 170)
        self.assertEqual(self.device_doc(self.b, T0 + timedelta(minutes=169))["trend"], {})

    def test_falling(self):
        for i in range(200):
            msg = json.dumps({"pressure_hpa": round(1000 - 0.02 * i, 2)})
            self.feed("home/garage/climate/state", msg, T0 + timedelta(minutes=i))
        self.assertEqual(self.device_doc(self.b, T0 + timedelta(minutes=199))["trend"], {"pressure_hpa": -3.6})

    def test_history_survives_a_restart(self):
        self.climb(self.b, 120)  # 2 hours, then the 07:05 reboot
        state = json.loads(json.dumps(self.b.save_state()))
        later = Bridge("uid1", "pi", "Raspberry Pi", T0 + timedelta(minutes=125))
        later.load_state(state, T0 + timedelta(minutes=125))
        self.climb(later, 80, first=120)  # minutes 120 .. 199
        self.assertEqual(self.device_doc(later, T0 + timedelta(minutes=199))["trend"]["pressure_hpa"], 1.8)

    def test_old_history_is_dropped(self):
        self.climb(self.b, 400)
        self.assertLessEqual(len(self.b.devices["garage-climate"].history), 196)  # 3 h 15 min


class Range(BridgeTest):
    H0 = T0.replace(minute=0, second=0)  # 09:00

    def temps(self, bridge, minutes, first=0, special=None):
        """A reading a minute at 60 °F, except for special minutes: {minute: temp_f}."""
        for i in range(first, first + minutes):
            msg = json.dumps({"temp_f": (special or {}).get(i, 60.0), "pressure_hpa": 950.0})
            bridge.on_message("home/garage/climate/state", msg.encode(), False, T0 + timedelta(minutes=i))

    def device_doc(self, bridge, minute):
        now = T0 + timedelta(minutes=minute)
        bridge.tick(now)
        return self.doc(bridge.on_refresh(int(now.timestamp()), now, lambda: SYSTEM), "devices/garage-climate")

    def test_includes_the_hour_in_progress(self):
        self.temps(self.b, 90, special={30: 58.5, 75: 61.25})  # 09:00 .. 10:29; 61.25 at 10:15
        d = self.device_doc(self.b, 89)
        self.assertEqual(d["range"], {"temp_f": {"min": 58.5, "max": 61.25},
                                      "pressure_hpa": {"min": 950.0, "max": 950.0}})
        self.assertEqual(d["range_since"], self.H0)

    def test_last_24_hours_only(self):
        self.temps(self.b, 26 * 60, special={0: 50.0, 1000: 70.0})  # 50 °F at 09:00, 70 °F at 01:40
        d = self.device_doc(self.b, 24 * 60 + 29)  # 09:29 the next day: 09:00's hour still counts
        self.assertEqual((d["range"]["temp_f"], d["range_since"]), ({"min": 50.0, "max": 70.0}, self.H0))
        d = self.device_doc(self.b, 25 * 60)  # 10:00: it doesn't
        self.assertEqual((d["range"]["temp_f"], d["range_since"]),
                         ({"min": 60.0, "max": 70.0}, self.H0 + timedelta(hours=1)))

    def test_old_hours_are_dropped(self):
        self.temps(self.b, 3 * 24 * 60)
        self.assertLessEqual(len(self.b.ranges["garage-climate"]), 25)

    def test_door_open_has_no_range(self):
        self.feed("home/garage/door/state", '{"open": 1}', T0)
        now = T0 + timedelta(hours=1)
        self.b.tick(now)
        d = self.doc(self.b.on_refresh(int(now.timestamp()), now, lambda: SYSTEM), "devices/garage-door")
        self.assertEqual(d["range"], {})

    def test_survives_a_restart(self):
        self.temps(self.b, 600, special={10: 55.0})  # 09:00 .. 18:59, then a restart
        state = json.loads(json.dumps(self.b.save_state()))
        now = T0 + timedelta(minutes=605)
        later = Bridge("uid1", "pi", "Raspberry Pi", now)
        later.load_state(state, now)
        self.temps(later, 5, first=605)
        d = self.device_doc(later, 609)
        self.assertEqual((d["range"]["temp_f"]["min"], d["range_since"]), (55.0, self.H0))


class Alerts(BridgeTest):
    def setUp(self):
        self.b = Bridge("uid1", "pi", "Raspberry Pi", T0, locations={"basement": {"name": "Basement"}})
        self.minute = 0

    def temp(self, temp_f, bridge=None, retained=False):
        """A reading a minute after the last one; returns the alerts it caused."""
        b = bridge or self.b
        self.minute += 1
        now = T0 + timedelta(minutes=self.minute)
        self.writes = b.on_message("home/basement/climate/state", reading(temp_f).encode(), retained, now)
        return [(a.kind, a.title) for a in b.take_alerts()]

    def test_too_hot_then_back_to_normal(self):
        self.assertEqual(self.temp(100), [])
        self.assertEqual(self.temp(110), [("high", "Basement too hot: 110°F")])
        self.assertEqual(self.doc(self.writes, "devices/basement-climate")["alert"]["state"], "high")
        self.assertEqual(self.temp(112), [])  # still too hot: no repeat
        self.assertEqual(self.temp(108), [])  # not 3 °F back yet
        self.assertEqual(self.temp(107), [("normal", "Basement back to normal: 107°F")])
        self.assertEqual(self.doc(self.writes, "devices/basement-climate")["alert"]["state"], "normal")

    def test_too_cold(self):
        self.temp(40)
        self.assertEqual(self.temp(31.5), [("low", "Basement too cold: 32°F")])
        self.assertEqual(self.temp(34), [])
        self.assertEqual(self.temp(35), [("normal", "Basement back to normal: 35°F")])

    def test_the_message(self):
        self.temp(100)
        now = T0 + timedelta(minutes=5)
        self.b.on_message("home/basement/climate/state", reading(111).encode(), False, now)
        [a] = self.b.take_alerts()
        self.assertEqual((a.device, a.kind, a.created), ("basement-climate", "high", now))
        self.assertEqual((a.title, a.body), ("Basement too hot: 111°F", "Basement climate: above your 110°F alert"))
        self.assertEqual(self.b.take_alerts(), [])

    def test_no_alert_at_startup(self):
        self.assertEqual(self.temp(115), [])  # already too hot when the bridge starts: no notification
        self.assertEqual(self.temp(120), [])
        self.assertEqual(self.temp(100), [])  # and no "back to normal" for an alert never sent
        self.assertEqual(self.temp(111), [("high", "Basement too hot: 111°F")])

    def test_retained_readings_never_alert(self):
        self.temp(100)
        self.assertEqual(self.temp(115, retained=True), [])
        self.assertEqual(self.temp(115), [("high", "Basement too hot: 115°F")])

    def test_at_most_one_alert_an_hour(self):
        self.temp(100)
        self.assertEqual(len(self.temp(111)), 1)
        self.assertEqual(len(self.temp(105)), 1)  # back to normal
        self.assertEqual(self.temp(111), [])  # too hot again within the hour: quiet
        self.assertEqual(self.temp(105), [])  # so no "back to normal" either
        self.minute += 60
        self.assertEqual(len(self.temp(111)), 1)

    def test_state_survives_a_restart(self):
        self.temp(100)
        self.temp(111)
        state = json.loads(json.dumps(self.b.save_state()))
        later = Bridge("uid1", "pi", "Raspberry Pi", T0 + timedelta(minutes=10),
                       locations={"basement": {"name": "Basement"}})
        later.load_state(state, T0 + timedelta(minutes=10))
        self.minute = 10
        self.assertEqual(self.temp(112, later), [])  # still too hot: no new alert
        self.assertEqual(self.temp(104, later), [("normal", "Basement back to normal: 104°F")])

    def test_crossing_while_the_bridge_was_stopped(self):
        self.temp(100)
        later = Bridge("uid1", "pi", "Raspberry Pi", T0 + timedelta(minutes=10))
        later.load_state(json.loads(json.dumps(self.b.save_state())), T0 + timedelta(minutes=10))
        self.assertEqual([k for k, _ in self.temp(111, later)], ["high"])  # a real change, not startup

    def test_thresholds_from_the_config(self):
        self.b = Bridge("uid1", "pi", "Raspberry Pi", T0, alerts={"low_f": 40, "high_f": 90})
        self.temp(60)
        self.assertEqual([k for k, _ in self.temp(39)], ["low"])
        self.assertEqual(self.doc(self.writes, "devices/basement-climate")["alert"],
                         {"state": "low", "since": T0 + timedelta(minutes=2), "low_f": 40.0, "high_f": 90.0,
                          "custom": False})

    def test_thresholds_from_the_app(self):
        self.temp(80)
        now = T0 + timedelta(minutes=1, seconds=20)
        writes = self.b.set_alert_settings({"basement-climate": {"low_f": 50, "high_f": 75}}, now)
        alert = self.doc(writes, "devices/basement-climate")["alert"]
        # applied at once to the latest reading: too hot, and the document says so
        self.assertEqual((alert["low_f"], alert["high_f"], alert["custom"], alert["state"]), (50.0, 75.0, True, "high"))
        self.assertEqual([a.kind for a in self.b.take_alerts()], ["high"])
        self.assertEqual(self.temp(80), [])  # still too hot
        self.assertEqual(self.b.set_alert_settings({"basement-climate": {"low_f": 50, "high_f": 75}}, now), [])
        writes = self.b.set_alert_settings({}, now)  # removed: back to the defaults, and to normal at once
        alert = self.doc(writes, "devices/basement-climate")["alert"]
        self.assertEqual((alert["high_f"], alert["state"]), (110.0, "normal"))
        self.assertEqual([a.title for a in self.b.take_alerts()], ["Basement back to normal: 80°F"])

    def test_new_thresholds_wait_for_a_live_reading(self):
        self.feed("home/basement/climate/state", reading(80), T0, retained=True)  # an old reading, replayed
        self.b.set_alert_settings({"basement-climate": {"low_f": 50, "high_f": 75}}, T0)
        self.assertEqual(self.b.take_alerts(), [])

    def test_unusable_thresholds_are_ignored(self):
        self.temp(80)
        for bad in [{"low_f": 80, "high_f": 70}, {"low_f": "cold", "high_f": 90}, {"high_f": 90},
                    {"low_f": True, "high_f": 90}, {"low_f": -100, "high_f": 90}, "40-90"]:
            self.b.set_alert_settings({"basement-climate": bad}, T0)
            self.assertEqual(self.b.alert_settings, {}, bad)

    def test_door_has_no_alert(self):
        writes = self.feed("home/garage/door/state", '{"open": 1}', T0)
        self.assertIsNone(self.doc(writes, "devices/garage-door")["alert"])


class Refresh(BridgeTest):
    def test_answer(self):
        self.online_with_reading()
        now = T0 + timedelta(minutes=3)
        r_ts = int(now.timestamp()) - 2
        self.assertTrue(self.b.wants_refresh(r_ts, 1, now))
        writes = self.b.on_refresh(r_ts, now, lambda: SYSTEM)
        self.assertEqual(sorted(short(writes)), ["devices/basement-climate", "hubs/pi"])
        hub = self.doc(writes, "hubs/pi")
        self.assertEqual((hub["answered"], hub["last_seen"], hub["state"]), (r_ts, now, "running"))
        self.assertTrue(hub["boards"]["basement"]["online"])
        self.assertFalse(self.b.wants_refresh(r_ts, 1, now))  # already answered
        self.assertTrue(self.b.wants_refresh(r_ts + 1, 0, now))  # r_cmd 0: refresh and notify

    def test_ignored(self):
        now = T0
        r_ts = int(now.timestamp())
        self.assertFalse(self.b.wants_refresh(r_ts, 3, now))  # reboot: not a refresh
        self.assertFalse(self.b.wants_refresh(r_ts - 20, 1, now))  # too old (e.g. left over at start)
        self.assertFalse(self.b.wants_refresh(None, 1, now))
        self.assertFalse(self.b.wants_refresh(True, 1, now))


class Reboot(BridgeTest):
    def test_new_request(self):
        now = T0
        r_ts = int(now.timestamp()) - 2
        self.assertTrue(self.b.wants_reboot(r_ts, 3, now))
        self.b.on_reboot(r_ts)
        self.assertFalse(self.b.wants_reboot(r_ts, 3, now))  # acted on already
        self.assertTrue(self.b.wants_reboot(r_ts + 1, 3, now))  # a newer one

    def test_ignored(self):
        now = T0
        r_ts = int(now.timestamp())
        self.assertFalse(self.b.wants_reboot(r_ts, 1, now))  # a refresh
        self.assertFalse(self.b.wants_reboot(r_ts, 0, now))
        self.assertFalse(self.b.wants_reboot(r_ts - 20, 3, now))  # too old: left over from before a restart
        self.assertFalse(self.b.wants_reboot(None, 3, now))
        self.assertFalse(self.b.wants_reboot(True, 3, now))

    def test_shutdown(self):
        now = T0
        r_ts = int(now.timestamp())
        self.assertTrue(self.b.wants_shutdown(r_ts, 4, now))
        self.assertFalse(self.b.wants_shutdown(r_ts, 3, now))  # a reboot
        self.assertFalse(self.b.wants_reboot(r_ts, 4, now))
        self.assertFalse(self.b.wants_refresh(r_ts, 4, now))
        self.b.on_reboot(r_ts)
        self.assertFalse(self.b.wants_shutdown(r_ts, 4, now))  # acted on already
        self.assertFalse(self.b.wants_shutdown(r_ts - 20, 4, now))  # too old

    def test_no_reboot_loop_after_restart(self):
        # The phone's clock may be ahead, so after the reboot the request can still look new: the
        # state file remembers it was acted on.
        now = T0
        r_ts = int(now.timestamp()) + 50
        self.assertTrue(self.b.wants_reboot(r_ts, 3, now))
        self.b.on_reboot(r_ts)
        state = json.loads(json.dumps(self.b.save_state()))
        after = Bridge("uid1", "pi", "Hub", now + timedelta(seconds=40))
        after.load_state(state, now + timedelta(seconds=40))
        self.assertFalse(after.wants_reboot(r_ts, 3, now + timedelta(seconds=40)))

    def test_device_without_live_reading_is_left_alone(self):
        self.feed("home/basement/climate/state", reading(), T0, retained=True)
        self.assertEqual(short(self.b.on_refresh(int(T0.timestamp()), T0, lambda: SYSTEM)), ["hubs/pi"])


class SavedState(BridgeTest):
    def readings(self, bridge, start, minutes):
        writes = []
        for i in range(minutes):
            writes += bridge.on_message("home/basement/climate/state", reading(66).encode(), False,
                                        start + timedelta(minutes=i))
        return writes

    def test_restart_within_the_hour_keeps_its_samples(self):
        self.readings(self.b, T0, 10)  # 09:00 .. 09:09
        state = json.loads(json.dumps(self.b.save_state()))
        later = Bridge("uid1", "pi", "Raspberry Pi", T0 + timedelta(minutes=12))
        self.assertEqual(later.load_state(state, T0 + timedelta(minutes=12)), [])
        self.readings(later, T0 + timedelta(minutes=15), 20)  # 09:15 .. 09:34
        writes = later.tick(T0 + timedelta(hours=1))
        self.assertEqual(self.doc(writes, "devices/basement-climate/hourly/2026121509")["samples"], 30)

    def test_hour_that_ended_while_stopped_is_written_at_start(self):
        self.readings(self.b, T0, 10)
        state = json.loads(json.dumps(self.b.save_state()))
        later = Bridge("uid1", "pi", "Raspberry Pi", T0 + timedelta(hours=1))
        writes = later.load_state(state, T0 + timedelta(hours=1))
        self.assertEqual(self.doc(writes, "devices/basement-climate/hourly/2026121509")["samples"], 10)

    def test_restored_hour_of_a_device_that_never_returns(self):
        self.readings(self.b, T0, 5)
        later = Bridge("uid1", "pi", "Raspberry Pi", T0 + timedelta(minutes=10))
        later.load_state(self.b.save_state(), T0 + timedelta(minutes=10))
        self.assertEqual(later.tick(T0 + timedelta(minutes=30)), [])
        writes = later.tick(T0 + timedelta(hours=1))
        self.assertEqual(self.doc(writes, "devices/basement-climate/hourly/2026121509")["samples"], 5)



ZURS = {"ssid": "Zurs-2. 4G", "ip": "192.168.0.118"}
NO_ADDRESS = {"ssid": "Zurs-2. 4G", "ip": None}
TICK = timedelta(seconds=30)


class Outages(BridgeTest):
    """The hub's own connection: an outage is reported in the hub document once Wi-Fi is back."""

    def run_ticks(self, start, span, link, online):
        """Ticks every 30 s from start for span; returns the time after the last and what came out."""
        t, writes, lines = start, [], []
        while t < start + span:
            w, line = self.b.network(t, link, online)
            writes += w
            lines += [line] if line else []
            t += TICK
        return t, writes, lines

    def test_no_address_for_hours(self):
        self.b.network(T0, ZURS, True)
        t, writes, lines = self.run_ticks(T0 + TICK, timedelta(hours=29), NO_ADDRESS, False)
        self.assertEqual(writes, [])  # nothing to write while the hub can't reach Firestore
        self.assertEqual(lines, ["connection lost: on Wi-Fi (Zurs-2. 4G) but no address from the router"])
        # Wi-Fi is back: the report goes out (and shows whether Firestore is reachable)
        writes, line = self.b.network(t, ZURS, None)
        report = self.doc(writes, "hubs/pi")["last_outage"]
        self.assertIsNone(line)
        self.assertEqual(report["start"], T0)
        self.assertEqual(report["causes"], {"no_address": 29 * 60})
        self.assertEqual(report["summary"], "on Wi-Fi (Zurs-2. 4G) but no address from the router for 29 h 0 min")
        self.assertEqual(self.doc(writes, "hubs/pi")["network"], ZURS)
        # It went through: the outage is over, logged, and not written again
        writes, line = self.b.network(t + TICK, ZURS, True)
        self.assertEqual(writes, [])
        self.assertTrue(line.startswith("back online after 29 h 0 min: on Wi-Fi (Zurs-2. 4G)"), line)
        self.assertIsNone(self.b.outage)

    def test_report_that_fails_is_written_again(self):
        self.b.network(T0, ZURS, True)
        t, _, _ = self.run_ticks(T0 + TICK, timedelta(minutes=30), NO_ADDRESS, None)
        writes, _ = self.b.network(t, ZURS, None)
        self.assertEqual(len(writes), 1)
        # Wi-Fi is back but the internet isn't: the report write failed
        t, writes, _ = self.run_ticks(t + TICK, timedelta(minutes=10), ZURS, False)
        self.assertEqual(writes, [])
        writes, line = self.b.network(t, ZURS, True)
        report = self.doc(writes, "hubs/pi")["last_outage"]
        self.assertEqual(report["causes"], {"no_address": 30, "no_internet": 10})
        self.assertIn("had an address but no internet for 10 min", report["summary"])
        self.assertIsNotNone(line)

    def test_no_internet_alone(self):
        self.b.network(T0, ZURS, True)
        t, writes, lines = self.run_ticks(T0 + TICK, timedelta(minutes=5), ZURS, False)
        self.assertEqual(lines, ["connection lost: had an address but no internet"])
        writes, line = self.b.network(t, ZURS, True)
        self.assertEqual(self.doc(writes, "hubs/pi")["last_outage"]["causes"], {"no_internet": 5})
        self.assertTrue(line.startswith("back online after 5 min"))

    def test_short_outage_only_logged(self):
        self.b.network(T0, ZURS, True)
        t, _, _ = self.run_ticks(T0 + TICK, timedelta(minutes=1), {"ssid": None, "ip": None}, None)
        writes, line = self.b.network(t, ZURS, None)
        self.assertEqual(writes, [])
        self.assertTrue(line.startswith("back online after 1 min: not on Wi-Fi for 1 min"), line)

    def test_link_unknown_goes_by_the_writes(self):
        self.assertEqual(self.b.network(T0, None, None), ([], None))
        writes, line = self.b.network(T0 + TICK, None, False)
        self.assertEqual(line, "connection lost: had an address but no internet")

    def test_hub_off_from_the_state_file(self):
        self.b.network(T0, ZURS, True)
        state = json.loads(json.dumps(self.b.save_state(T0)))
        b = Bridge("uid1", "pi", "Raspberry Pi", T0 + timedelta(minutes=20))
        b.load_state(state, T0 + timedelta(minutes=20))
        writes, line = b.network(T0 + timedelta(minutes=20, seconds=30), ZURS, True)
        report = [w for w in writes if w.path == "sensors/uid1/hubs/pi"][0].data["last_outage"]
        self.assertEqual(report["causes"], {"hub_off": 20})
        self.assertEqual(report["summary"], "the hub was off or the bridge wasn't running for 20 min")

    def test_quick_restart_is_not_an_outage(self):
        state = json.loads(json.dumps(self.b.save_state(T0)))
        b = Bridge("uid1", "pi", "Raspberry Pi", T0 + timedelta(minutes=1))
        b.load_state(state, T0 + timedelta(minutes=1))
        self.assertIsNone(b.outage)
        self.assertEqual(b.network(T0 + timedelta(minutes=1, seconds=30), ZURS, True), ([], None))

    def test_outage_going_on_when_stopped_carries_on(self):
        self.b.network(T0, ZURS, True)
        t, _, _ = self.run_ticks(T0 + TICK, timedelta(hours=2), NO_ADDRESS, None)
        state = json.loads(json.dumps(self.b.save_state(t)))
        b = Bridge("uid1", "pi", "Raspberry Pi", t + timedelta(minutes=1))
        b.load_state(state, t + timedelta(minutes=1))  # a quick restart, but during an outage
        writes, _ = b.network(t + timedelta(minutes=1, seconds=30), ZURS, True)
        report = [w for w in writes if w.path == "sensors/uid1/hubs/pi"][0].data["last_outage"]
        self.assertEqual(report["causes"], {"no_address": 120, "hub_off": 1})


if __name__ == "__main__":
    unittest.main()
