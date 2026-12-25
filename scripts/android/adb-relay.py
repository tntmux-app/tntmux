#!/usr/bin/env python3
"""A device's 127.0.0.1:PORT carried to this machine's 127.0.0.1:TARGET over adb's own streams.

run-device-tests.sh uses this when `adb reverse` can't reach its harness: reverse connects on the machine that runs the
adb server, and that can be another machine than this one (here the server is reached over the network, so a
phone's reverse lands there). On the device, toybox nc listens on PORT and, for each connection, starts a child that
announces a port of its own on stderr and bridges the connection to the first connection made there. Here, each
announcement opens an adb `tcp:` stream to that port through the adb server and joins it to a new connection to
TARGET. Whichever side closes, the other is closed. Nothing is written to the device (SELinux keeps the shell from
making FIFOs in /data/local/tmp).

It talks to the adb server ANDROID_ADB_SERVER_PORT names, as adb does (5037 by default).
Runs until SIGTERM or SIGINT, then stops its device listener. Test-only: TARGET is a disposable local harness.
usage: adb-relay.py ADB SERIAL PORT TARGET
"""

import os
import shlex
import signal
import socket
import subprocess
import sys
import threading
import time

# Each connection's own port, from its child's PID; nc fails to bind one in use, which ends just that connection.
CHILD = 'q=$((40000 + $$ % 20000)); echo "relay $q" >&2; exec toybox nc -s 127.0.0.1 -p "$q" -l'


def stop(*_):
    raise SystemExit(0)


def exactly(connection: socket.socket, count: int) -> bytes:
    data = b""
    while len(data) < count:
        chunk = connection.recv(count - len(data))
        if not chunk:
            raise OSError("the adb server closed the stream")
        data += chunk
    return data


def device_stream(serial: str, port: int) -> socket.socket:
    """A byte stream to the device's 127.0.0.1:[port] through the adb server (what `adb forward` opens per
    connection); OSError while nothing listens there."""
    server = socket.create_connection(
        ("127.0.0.1", int(os.environ.get("ANDROID_ADB_SERVER_PORT", "5037"))),
        timeout=10,
    )
    try:
        for request in (f"host:transport:{serial}", f"tcp:{port}"):
            server.sendall(b"%04x" % len(request) + request.encode())
            status = exactly(server, 4)
            if status != b"OKAY":
                reason = (
                    exactly(server, int(exactly(server, 4), 16))
                    if status == b"FAIL"
                    else status
                )
                raise OSError(f"{request}: {reason.decode(errors='replace')}")
    except BaseException:
        server.close()
        raise
    server.settimeout(None)
    return server


def pump(source: socket.socket, sink: socket.socket) -> None:
    """Copies [source] to [sink] until it ends, then ends [sink]'s writing; an error ends both."""
    try:
        while chunk := source.recv(65536):
            sink.sendall(chunk)
        sink.shutdown(socket.SHUT_WR)
    except OSError:
        for side in (source, sink):
            try:
                side.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass


def log(message: str) -> None:
    print(
        f"adb-relay {time.strftime('%H:%M:%S')}: {message}",
        file=sys.stderr,
        flush=True,
    )


def join(serial: str, port: int, target: int) -> None:
    """Joins the device connection waiting on [port] to a new connection to [target]."""
    # The child announces its port just before nc binds it.
    deadline = time.monotonic() + 5
    while True:
        try:
            device = device_stream(serial, port)
            break
        except OSError as error:
            if time.monotonic() > deadline:
                log(f"connection {port} never reached: {error}")
                return
            time.sleep(0.02)
    try:
        host = socket.create_connection(("127.0.0.1", target), timeout=10)
        host.settimeout(None)
    except OSError as error:
        # The device's side ends too: its app sees the connection close.
        log(f"connection {port} refused by the target: {error}")
        device.close()
        return
    log(f"connection {port} open")
    upward = threading.Thread(target=pump, args=(device, host), daemon=True)
    upward.start()
    pump(host, device)
    upward.join()
    device.close()
    host.close()
    log(f"connection {port} closed")


def main(argv: list[str]) -> int:
    if len(argv) != 5 or not argv[3].isdigit() or not argv[4].isdigit():
        print("usage: adb-relay.py ADB SERIAL PORT TARGET", file=sys.stderr)
        return 2
    adb, serial, port, target = argv[1], argv[2], int(argv[3]), int(argv[4])
    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    listen = f"toybox nc -s 127.0.0.1 -p {port} -L"
    # No PTY (-T): stderr comes apart from stdout, and carries the announcements.
    listener = subprocess.Popen(
        [
            adb,
            "-s",
            serial,
            "shell",
            "-T",
            f"exec {listen} sh -c {shlex.quote(CHILD)}",
        ],
        stdin=subprocess.DEVNULL,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.PIPE,
    )
    try:
        for line in listener.stderr:
            words = line.decode(errors="replace").split()
            if len(words) == 2 and words[0] == "relay" and words[1].isdigit():
                threading.Thread(
                    target=join,
                    args=(serial, int(words[1]), target),
                    daemon=True,
                ).start()
            else:
                sys.stderr.write(line.decode(errors="replace"))
    finally:
        # A second signal must not cut this short and leave the device listening.
        signal.signal(signal.SIGTERM, signal.SIG_IGN)
        signal.signal(signal.SIGINT, signal.SIG_IGN)
        # Ending an adb client leaves its device command running: stop the listener and its connections' children
        # there ([t] keeps this command's own shell out of the match).
        stop_device = f"for p in $(pgrep -f '[t]{listen[1:]}'); do pkill -P $p; kill $p; done"
        try:
            subprocess.run(
                [adb, "-s", serial, "shell", stop_device],
                stdin=subprocess.DEVNULL,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                timeout=15,
                check=False,
            )
        except subprocess.TimeoutExpired:
            pass
        listener.kill()
        listener.wait()
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
