import asyncio
import json
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

from fastapi.testclient import TestClient
from starlette.websockets import WebSocketDisconnect

from libs.loop_remote import create_app
from libs.paired_link import Peer


class PairedLinkTests(unittest.TestCase):
    root = "wss://testserver/v1/sim/ws/bridge/"
    hello = b"\x01" + bytes(16) + b"\x04" + bytes(64)
    frame = b"\x02" + bytes(64)

    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        base = Path(directory.name)
        self.credentials = base / "devices.json"
        self.devices = {
            "a": {"token": "a" * 32, "roles": ["sim-watch"]},
            "b": {"token": "b" * 32, "roles": ["sim-watch"]},
            "c": {"token": "c" * 32, "roles": ["sim-control"]},
        }
        self.credentials.write_text(json.dumps(self.devices), encoding="utf-8")
        self.client = self.enterContext(
            TestClient(create_app("loop", base / "loop.db", self.credentials))
        )

    def socket(self, side, device="a", root=None):
        return self.client.websocket_connect(
            (root or self.root) + side,
            headers={"Authorization": "Bearer " + device * 32},
        )

    def pair(self, device="a"):
        phone = self.enterContext(self.socket("phone", device))
        self.assertEqual(phone.receive_text(), "waiting")
        watch = self.enterContext(self.socket("watch", device))
        self.assertEqual(watch.receive_text(), "joined")
        self.assertEqual(phone.receive_text(), "joined")
        phone.send_bytes(self.hello)
        self.assertEqual(watch.receive_bytes(), self.hello)
        watch.send_bytes(self.hello)
        self.assertEqual(phone.receive_bytes(), self.hello)
        return phone, watch

    def test_only_tls_and_watch_credential(self):
        for url, device in [
            (self.root, "c"),
            (self.root, "d"),
            (self.root.replace("wss:", "ws:"), "a"),
        ]:
            with (
                self.assertRaises(WebSocketDisconnect),
                self.socket("phone", device, url),
            ):
                self.fail("unauthorized")

    def test_duplex_order_exclusivity_and_isolation(self):
        phone, watch = self.pair()
        other_phone, other_watch = self.pair("b")
        for side in ("watch", "phone"):
            with self.socket(side) as extra:
                self.assertEqual(extra.receive()["code"], 1013)
        for n in range(4):
            phone.send_bytes(self.frame + bytes([n]))
        other_phone.send_bytes(self.frame + b"other")
        self.assertEqual(other_watch.receive_bytes(), self.frame + b"other")
        for n in range(4):
            self.assertEqual(watch.receive_bytes(), self.frame + bytes([n]))
        watch.send_bytes(self.frame + b"result")
        self.assertEqual(phone.receive_bytes(), self.frame + b"result")

    def test_watch_first_and_no_offline_queue(self):
        with self.socket("watch") as watch:
            self.assertEqual(watch.receive_text(), "waiting")
            watch.send_bytes(self.hello)
            self.assertEqual(watch.receive()["code"], 1008)
        with self.socket("watch") as watch:
            self.assertEqual(watch.receive_text(), "waiting")
            with self.socket("phone") as phone:
                self.assertEqual(phone.receive_text(), "joined")
                self.assertEqual(watch.receive_text(), "joined")
                phone.close()
                self.assertEqual(watch.receive()["code"], 1000)
        self.pair()

    def test_cannot_request_before_peer_hello(self):
        with self.socket("phone") as phone, self.socket("watch") as watch:
            self.assertEqual(phone.receive_text(), "waiting")
            self.assertEqual(phone.receive_text(), "joined")
            self.assertEqual(watch.receive_text(), "joined")
            phone.send_bytes(self.hello)
            self.assertEqual(watch.receive_bytes(), self.hello)
            phone.send_bytes(self.frame)
            self.assertEqual(phone.receive()["code"], 1008)
            self.assertEqual(watch.receive()["type"], "websocket.close")

    def test_slow_peer_has_bounded_queue_and_no_retained_frames_on_close(self):
        watch = Peer(hello=True)
        phone = Peer(other=watch, hello=True)
        watch.other = phone
        for _ in range(watch.outbox.maxsize):
            phone.forward(self.frame)
        with self.assertRaises(asyncio.QueueFull):
            phone.forward(self.frame)
        watch.stop()
        self.assertIsNone(watch.outbox.get_nowait())
        self.assertTrue(watch.outbox.empty())
        with self.assertRaises(ValueError):
            phone.forward(self.frame)

    def test_disallow_early_or_oversized_frames_and_repeat_hello(self):
        with self.socket("phone") as phone:
            self.assertEqual(phone.receive_text(), "waiting")
            with self.socket("watch") as watch:
                self.assertEqual(watch.receive_text(), "joined")
                self.assertEqual(phone.receive_text(), "joined")
                phone.send_bytes(self.frame)
                self.assertEqual(phone.receive()["code"], 1008)
                self.assertEqual(watch.receive()["type"], "websocket.close")
        for payload in [self.hello, b"", self.frame + bytes(2048)]:
            phone, watch = self.pair()
            phone.send_bytes(payload)
            self.assertEqual(phone.receive()["code"], 1008)
            self.assertEqual(watch.receive()["type"], "websocket.close")

    def test_revoke_open_pair(self):
        phone, watch = self.pair()
        self.credentials.write_text("{}", encoding="utf-8")
        watch.send_bytes(self.frame)
        self.assertEqual(watch.receive()["code"], 1008)
        self.assertEqual(phone.receive()["type"], "websocket.close")

    def test_lost_peer_expires_without_frames(self):
        with patch("libs.paired_link.PULSE", 0.015), self.socket("watch") as watch:
            self.assertEqual(watch.receive_text(), "waiting")
            for _ in range(6):
                event = watch.receive()
                if event["type"] == "websocket.close":
                    break
                self.assertEqual(event["text"], "pulse")
            self.assertEqual(event["type"], "websocket.close")
