"""`scripts/android/adb-relay.py` against a fake adb server and target: no device or adb needed."""

import importlib.util
import os
from pathlib import Path
import socket
import threading
import unittest
from unittest.mock import patch

SPEC = importlib.util.spec_from_file_location(
    "adb_relay", Path(__file__).resolve().parents[1] / "android/adb-relay.py"
)
relay = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(relay)


def listener():
    server = socket.socket()
    server.bind(("127.0.0.1", 0))
    server.listen()
    server.settimeout(10)
    return server


def request(connection):
    return relay.exactly(
        connection, int(relay.exactly(connection, 4), 16)
    ).decode()


class FakeAdbServer:
    """Answers host:transport and tcp: requests as the adb server does; a stream it opens is handed to [streams]."""

    def __init__(self, listening_ports):
        self.server = listener()
        self.listening = listening_ports
        self.requests = []
        self.streams = []
        self.opened = threading.Event()
        threading.Thread(target=self.serve, daemon=True).start()

    @property
    def port(self):
        return self.server.getsockname()[1]

    def serve(self):
        while True:
            try:
                connection, _ = self.server.accept()
            except OSError:
                return
            transport = request(connection)
            self.requests.append(transport)
            connection.sendall(b"OKAY")
            service = request(connection)
            self.requests.append(service)
            if int(service.removeprefix("tcp:")) in self.listening:
                connection.sendall(b"OKAY")
                self.streams.append(connection)
                self.opened.set()
            else:
                connection.sendall(b"FAIL0006closed")
                connection.close()

    def close(self):
        self.server.close()


class AdbRelayTests(unittest.TestCase):
    def setUp(self):
        self.logged = []
        patcher = patch.object(relay, "log", self.logged.append)
        patcher.start()
        self.addCleanup(patcher.stop)

    def test_a_device_stream_frames_its_requests_and_fails_where_nothing_listens(
        self,
    ):
        adb = FakeAdbServer({47001})
        self.addCleanup(adb.close)
        with patch.dict(os.environ, {"ANDROID_ADB_SERVER_PORT": str(adb.port)}):
            with self.assertRaisesRegex(OSError, "tcp:47002: closed"):
                relay.device_stream("SERIAL1", 47002)
            stream = relay.device_stream("SERIAL1", 47001)
        stream.close()
        self.assertEqual(
            [
                "host:transport:SERIAL1",
                "tcp:47002",
                "host:transport:SERIAL1",
                "tcp:47001",
            ],
            adb.requests,
        )

    def test_a_joined_connection_carries_both_ways_and_ends_with_its_target(
        self,
    ):
        adb = FakeAdbServer({47003})
        self.addCleanup(adb.close)
        target = listener()
        self.addCleanup(target.close)
        received = []

        def serve_target():
            connection, _ = target.accept()
            connection.sendall(b"SSH-2.0-fake\r\n")
            received.append(relay.exactly(connection, 5))
            connection.sendall(b"HELLO")
            connection.close()

        threading.Thread(target=serve_target, daemon=True).start()
        with patch.dict(os.environ, {"ANDROID_ADB_SERVER_PORT": str(adb.port)}):
            joined = threading.Thread(
                target=relay.join,
                args=("SERIAL1", 47003, target.getsockname()[1]),
                daemon=True,
            )
            joined.start()
            self.assertTrue(adb.opened.wait(10))
            device = adb.streams[0]
            device.settimeout(10)
            self.assertEqual(b"SSH-2.0-fake\r\n", relay.exactly(device, 14))
            device.sendall(b"hello")
            self.assertEqual(b"HELLO", relay.exactly(device, 5))
            # The target closed: so does the device's side, and adb (no half-close) then closes the whole stream.
            self.assertEqual(b"", device.recv(1))
            device.close()
            joined.join(10)
        self.assertFalse(joined.is_alive())
        self.assertEqual([b"hello"], received)

    def test_a_refused_target_closes_the_device_side(self):
        adb = FakeAdbServer({47004})
        self.addCleanup(adb.close)
        closed = listener()
        port = closed.getsockname()[1]
        closed.close()
        with patch.dict(os.environ, {"ANDROID_ADB_SERVER_PORT": str(adb.port)}):
            relay.join("SERIAL1", 47004, port)
        self.assertTrue(adb.opened.wait(10))
        device = adb.streams[0]
        device.settimeout(10)
        self.assertEqual(b"", device.recv(1))
        self.assertIn("refused by the target", self.logged[-1])


if __name__ == "__main__":
    unittest.main()
