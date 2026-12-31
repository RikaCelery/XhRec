#!/usr/bin/env python3
"""Loopback-only asyncio keep-alive HTTP origin for docker/network-benchmark.sh. No external I/O."""
import argparse
import asyncio

BODY = b'{"ok":true,"message":"xhrec loopback payload","items":["alpha","beta","gamma"]}'


async def handle(reader: asyncio.StreamReader, writer: asyncio.StreamWriter):
    try:
        while True:
            header = await reader.readuntil(b"\r\n\r\n")
            first = header.split(b"\r\n", 1)[0]
            parts = first.split()
            if len(parts) < 2:
                break
            path = parts[1]
            length = 0
            for line in header.split(b"\r\n")[1:]:
                if line.lower().startswith(b"content-length:"):
                    length = int(line.split(b":", 1)[1].strip())
            if length:
                await reader.readexactly(length)
            if path.startswith(b"/health"):
                body, ctype = b"ok\n", b"text/plain"
            else:
                if path.startswith(b"/hold"):
                    try:
                        from urllib.parse import parse_qs, urlsplit
                        delay = float(parse_qs(urlsplit(path.decode()).query).get("delay", ["0.2"])[0])
                        if delay > 0:
                            await asyncio.sleep(delay)
                    except Exception:
                        pass
                body, ctype = BODY, b"application/json"
            response = (b"HTTP/1.1 200 OK\r\nContent-Type: " + ctype +
                        b"\r\nContent-Length: " + str(len(body)).encode() +
                        b"\r\nConnection: keep-alive\r\nCache-Control: no-store\r\n\r\n" + body)
            writer.write(response)
            await writer.drain()
    except (asyncio.IncompleteReadError, ConnectionError, asyncio.LimitOverrunError, BrokenPipeError):
        pass
    finally:
        try:
            writer.close()
            await writer.wait_closed()
        except Exception:
            pass


async def main(port: int):
    server = await asyncio.start_server(handle, "127.0.0.1", port, backlog=4096, limit=65536)
    print(f"NETWORK_BENCH_SERVER_READY port={port}", flush=True)
    async with server:
        await server.serve_forever()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, required=True)
    args = parser.parse_args()
    try:
        asyncio.run(main(args.port))
    except KeyboardInterrupt:
        pass
