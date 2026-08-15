"""Vehicle gateway protocol and state regression tests."""

import asyncio
import os
import tempfile
import time
import unittest
from unittest import mock


os.environ.setdefault("VEHICLE_API_TOKEN", "test-token")
os.environ.setdefault("VEHICLE_LOG_FILE", os.path.join(tempfile.gettempdir(), "vehicle-gateway-test.log"))
os.environ.setdefault("VEHICLE_STATE_FILE", os.path.join(tempfile.gettempdir(), "vehicle-gateway-test-state.json"))
os.environ.setdefault("VEHICLE_ADMIN_AUDIT", os.path.join(tempfile.gettempdir(), "vehicle-gateway-test-audit.log"))

import vehicle_gateway as gateway  # noqa: E402


class LocationParserTests(unittest.TestCase):
    def test_standard_gps_and_hemisphere(self):
        self.assertEqual(
            gateway.parse_locations("config,gps,ok,E,112.9300000,N,28.1700000"),
            [(112.93, 28.17)],
        )
        self.assertEqual(
            gateway.parse_locations("config,gps,ok,W,112.9300000,S,28.1700000"),
            [(-112.93, -28.17)],
        )

    def test_gpsext_rejects_invalid_fix_and_zero(self):
        self.assertEqual(
            gateway.parse_locations("config,gps,ok,0,E,112.9300000,N,28.1700000,0,0"),
            [],
        )
        self.assertEqual(gateway.parse_locations("000.0000000_000.0000000"), [])

    def test_fixed_dtu_format(self):
        self.assertEqual(gateway.parse_locations("112.9300000_28.1700000"), [(112.93, 28.17)])


class MileageTests(unittest.TestCase):
    def setUp(self):
        gateway.state = {
            "devices": {
                "niu-g0": {
                    "hardware_status": {"mode": "REMOTE_BORROW", "power": 1},
                    "total_mileage_m": 0.0,
                }
            }
        }

    def test_counts_only_continuous_unlocked_motion(self):
        timestamps = iter(
            [
                "2026-08-08T00:00:00+00:00",
                "2026-08-08T00:00:10+00:00",
                "2026-08-08T00:00:20+00:00",
                "2026-08-08T00:00:30+00:00",
            ]
        )
        with mock.patch.object(gateway, "now_iso", side_effect=lambda: next(timestamps)), mock.patch.object(
            gateway, "save_state"
        ):
            gateway.record_location("niu-g0", 112.9300000, 28.1700000)
            gateway.record_location("niu-g0", 112.9301200, 28.1700000)
            counted = gateway.state["devices"]["niu-g0"]["total_mileage_m"]
            self.assertGreater(counted, 5.0)

            gateway.state["devices"]["niu-g0"]["hardware_status"] = {"mode": "LOCKED", "power": 0}
            gateway.record_location("niu-g0", 112.9400000, 28.1700000)
            gateway.state["devices"]["niu-g0"]["hardware_status"] = {"mode": "REMOTE_BORROW", "power": 1}
            gateway.record_location("niu-g0", 112.9500000, 28.1700000)
            self.assertAlmostEqual(gateway.state["devices"]["niu-g0"]["total_mileage_m"], counted)


class OtaReplyTests(unittest.IsolatedAsyncioTestCase):
    async def test_ignores_unrelated_record(self):
        inbox = asyncio.Queue()
        await inbox.put("STATUS,mode=LOCKED")
        await inbox.put("OTA_READY 4096")
        self.assertEqual(await gateway.wait_for_ota_reply(inbox, "OTA_READY", 0.5), "OTA_READY 4096")

    async def test_propagates_device_failure(self):
        inbox = asyncio.Queue()
        await inbox.put("OTA_FAIL OTA_BEGIN_REJECTED")
        with self.assertRaisesRegex(RuntimeError, "OTA_BEGIN_REJECTED"):
            await gateway.wait_for_ota_reply(inbox, "OTA_READY", 0.5)


class SecurityStateTests(unittest.TestCase):
    class Writer:
        def __init__(self, closing=False):
            self.closing = closing

        def is_closing(self):
            return self.closing

    def tearDown(self):
        gateway.connections.clear()
        gateway.admin_sessions.clear()

    def test_stale_persisted_connected_flag_is_not_online(self):
        item = {"connected": True, "last_seen": "2026-08-08T00:00:00+00:00"}
        self.assertFalse(gateway.device_is_online("niu-g0", item))

    def test_live_recent_writer_is_online(self):
        gateway.connections["niu-g0"] = self.Writer()
        item = {"connected": True, "last_seen": gateway.now_iso()}
        self.assertTrue(gateway.device_is_online("niu-g0", item))

    def test_admin_mutation_requires_csrf(self):
        session_id = "session"
        gateway.admin_sessions[session_id] = {
            "username": "admin", "csrf_token": "csrf", "expires": time.time() + 60,
        }
        base_headers = {"Cookie": f"admin_session={session_id}", "Origin": gateway.ADMIN_ORIGIN}
        self.assertIsNone(gateway.admin_mutation_user(base_headers))
        self.assertEqual(gateway.admin_mutation_user({**base_headers, "X-CSRF-Token": "csrf"}), "admin")
        self.assertIsNone(gateway.admin_mutation_user({**base_headers, "Origin": "https://evil.example", "X-CSRF-Token": "csrf"}))


if __name__ == "__main__":
    unittest.main()
