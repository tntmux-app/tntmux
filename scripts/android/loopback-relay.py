#!/usr/bin/env python3
"""A TCP relay from this machine's loopback to HOST:PORT, for an emulator to reach a container that publishes no port:
run-device-tests.sh's "programs" mode, whose host is a harness container on an internal network. The emulator reaches
this machine's loopback as 10.0.2.2.

    loopback-relay.py HOST PORT

Listens on 127.0.0.1 only, at a port the system picks, and prints that port once listening; then relays each
connection, each direction until it ends, until it is killed.
"""

from __future__ import annotations

import asyncio
import sys


async def pipe(
    reader: asyncio.StreamReader, writer: asyncio.StreamWriter
) -> None:
    """One direction, until its end, which goes on as the end of what this side writes."""
    try:
        while data := await reader.read(65536):
            writer.write(data)
            await writer.drain()
        if writer.can_write_eof():
            writer.write_eof()
    except (ConnectionError, OSError):
        writer.close()


async def serve(host: str, port: int) -> None:
    async def relay(
        reader: asyncio.StreamReader, writer: asyncio.StreamWriter
    ) -> None:
        try:
            upstream_reader, upstream_writer = await asyncio.open_connection(
                host, port
            )
        except OSError:
            writer.close()
            return
        try:
            await asyncio.gather(
                pipe(reader, upstream_writer), pipe(upstream_reader, writer)
            )
        finally:
            writer.close()
            upstream_writer.close()

    server = await asyncio.start_server(relay, "127.0.0.1", 0)
    print(server.sockets[0].getsockname()[1], flush=True)
    async with server:
        await server.serve_forever()


def main(argv: list[str]) -> int:
    if len(argv) != 2 or not argv[1].isdigit():
        print(__doc__.split("\n\n")[1], file=sys.stderr)
        return 2
    asyncio.run(serve(argv[0], int(argv[1])))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
