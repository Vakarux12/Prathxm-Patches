#!/usr/bin/env python3
"""
Lightweight multi-client UCI TCP bridge for remote Stockfish analysis.

Each TCP connection gets its own Stockfish subprocess speaking standard UCI
line-by-line over the socket (with TCP_NODELAY enabled for low-latency streaming).

Optional authentication:
  If --token / STOCKFISH_SERVER_TOKEN is set, the client must send:
      AUTH <token>
  as the first line. The server replies AUTHOK (or AUTHERR and closes).
  If no token is set, an optional leading AUTH line still receives AUTHOK,
  while raw UCI clients (e.g. starting directly with `uci`) also work.
"""

import argparse
import asyncio
import hmac
import logging
import os
import re
import shutil
import signal
import socket
import sys
from typing import Optional

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(message)s",
)
log = logging.getLogger("stockfish-uci")

SETOPTION_RE = re.compile(
    r"^setoption\s+name\s+(.+?)(?:\s+value\s+(.*))?$",
    re.IGNORECASE,
)

BLOCKED_OPTIONS = {
    "debug log file",
    "evalfile",
    "evalfilesmall",
    "syzygypath",
}


class Config:
    def __init__(
        self,
        binary: str,
        binds: list[str],
        port: int,
        token: str,
        max_sessions: int,
        max_threads: int,
        max_hash: int,
        idle_timeout: float,
    ) -> None:
        self.binary = binary
        self.binds = binds
        self.port = port
        self.token = token
        self.max_sessions = max_sessions
        self.max_threads = max_threads
        self.max_hash = max_hash
        self.idle_timeout = idle_timeout


def sanitize_command(line: str, cfg: Config) -> Optional[str]:
    """Clamp Threads/Hash and strip filesystem-touching UCI options."""
    cmd = line.strip()
    if not cmd:
        return None
    m = SETOPTION_RE.match(cmd)
    if not m:
        return cmd
    name = " ".join(m.group(1).strip().split())
    lower = name.lower()
    value = m.group(2).strip() if m.group(2) is not None else None

    if lower in BLOCKED_OPTIONS:
        log.warning("Blocked remote setoption: %s", name)
        return None
    if lower == "threads" and value is not None:
        try:
            n = max(1, min(cfg.max_threads, int(value)))
            return f"setoption name Threads value {n}"
        except ValueError:
            return None
    if lower == "hash" and value is not None:
        try:
            n = max(1, min(cfg.max_hash, int(value)))
            return f"setoption name Hash value {n}"
        except ValueError:
            return None
    return cmd


class StockfishServer:
    def __init__(self, cfg: Config) -> None:
        self.cfg = cfg
        self.active_sessions = 0
        self.session_counter = 0

    async def handle_client(
        self,
        reader: asyncio.StreamReader,
        writer: asyncio.StreamWriter,
    ) -> None:
        peer = writer.get_extra_info("peername")
        sock = writer.get_extra_info("socket")
        if sock is not None:
            try:
                sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
            except OSError:
                pass

        if self.active_sessions >= self.cfg.max_sessions:
            log.warning("Rejecting %s: max sessions (%d) reached", peer, self.cfg.max_sessions)
            try:
                writer.write(b"info string server busy: max sessions reached\n")
                await writer.drain()
            except OSError:
                pass
            writer.close()
            return

        self.active_sessions += 1
        self.session_counter += 1
        sid = self.session_counter
        proc: Optional[asyncio.subprocess.Process] = None
        log.info("[#%d] Connected from %s (active=%d)", sid, peer, self.active_sessions)

        try:
            first_raw = await asyncio.wait_for(reader.readline(), timeout=15.0)
            if not first_raw:
                return
            first_line = first_raw.decode("utf-8", errors="replace").strip()

            pending_first: Optional[str] = None
            if self.cfg.token:
                if not first_line.startswith("AUTH "):
                    writer.write(b"AUTHERR\n")
                    await writer.drain()
                    log.warning("[#%d] Missing AUTH from %s", sid, peer)
                    return
                provided = first_line[5:].strip()
                if not hmac.compare_digest(provided, self.cfg.token):
                    writer.write(b"AUTHERR\n")
                    await writer.drain()
                    log.warning("[#%d] Invalid AUTH token from %s", sid, peer)
                    return
                writer.write(b"AUTHOK\n")
                await writer.drain()
            else:
                if first_line.upper().startswith("AUTH"):
                    writer.write(b"AUTHOK\n")
                    await writer.drain()
                else:
                    pending_first = first_line

            proc = await asyncio.create_subprocess_exec(
                self.cfg.binary,
                stdin=asyncio.subprocess.PIPE,
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.STDOUT,
            )
            assert proc.stdin is not None and proc.stdout is not None

            async def send_to_engine(raw_line: str) -> bool:
                cmd = sanitize_command(raw_line, self.cfg)
                if cmd is None:
                    return True
                proc.stdin.write((cmd + "\n").encode("utf-8"))
                await proc.stdin.drain()
                return cmd.lower() != "quit"

            if pending_first is not None:
                if not await send_to_engine(pending_first):
                    return

            async def client_to_engine() -> None:
                while True:
                    raw = await asyncio.wait_for(
                        reader.readline(),
                        timeout=self.cfg.idle_timeout,
                    )
                    if not raw:
                        break
                    line = raw.decode("utf-8", errors="replace")
                    if not await send_to_engine(line):
                        break

            async def engine_to_client() -> None:
                while True:
                    raw = await proc.stdout.readline()
                    if not raw:
                        break
                    writer.write(raw)
                    await writer.drain()

            t_in = asyncio.create_task(client_to_engine())
            t_out = asyncio.create_task(engine_to_client())
            done, pending = await asyncio.wait(
                {t_in, t_out},
                return_when=asyncio.FIRST_COMPLETED,
            )
            for task in pending:
                task.cancel()
                try:
                    await task
                except (asyncio.CancelledError, OSError, asyncio.TimeoutError):
                    pass
            for task in done:
                exc = task.exception()
                if exc and not isinstance(exc, (ConnectionResetError, BrokenPipeError, asyncio.TimeoutError)):
                    log.debug("[#%d] Stream ended with %r", sid, exc)
        except asyncio.TimeoutError:
            log.info("[#%d] Timed out (%s)", sid, peer)
        except (ConnectionResetError, BrokenPipeError, OSError):
            pass
        finally:
            if proc is not None and proc.returncode is None:
                try:
                    if proc.stdin is not None and not proc.stdin.is_closing():
                        proc.stdin.write(b"quit\n")
                        await proc.stdin.drain()
                        proc.stdin.close()
                except OSError:
                    pass
                try:
                    await asyncio.wait_for(proc.wait(), timeout=2.0)
                except asyncio.TimeoutError:
                    proc.kill()
                    await proc.wait()
            try:
                writer.close()
                await writer.wait_closed()
            except OSError:
                pass
            self.active_sessions -= 1
            log.info("[#%d] Disconnected %s (active=%d)", sid, peer, self.active_sessions)


async def run_server(cfg: Config) -> None:
    srv = StockfishServer(cfg)
    servers: list[asyncio.AbstractServer] = []
    for host in cfg.binds:
        s = await asyncio.start_server(srv.handle_client, host=host, port=cfg.port)
        servers.append(s)
        addrs = ", ".join(str(sock.getsockname()) for sock in s.sockets or [])
        log.info("Listening on %s (binary=%s, max_sessions=%d, max_threads=%d, max_hash=%dMB, auth=%s)",
                 addrs, cfg.binary, cfg.max_sessions, cfg.max_threads, cfg.max_hash,
                 "required" if cfg.token else "none")

    stop_event = asyncio.Event()
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            loop.add_signal_handler(sig, stop_event.set)
        except NotImplementedError:
            pass

    await stop_event.wait()
    log.info("Shutting down...")
    for s in servers:
        s.close()
        await s.wait_closed()


def main() -> None:
    default_bin = shutil.which("stockfish") or os.path.expanduser("~/.local/bin/stockfish")
    parser = argparse.ArgumentParser(description="Remote Stockfish UCI TCP bridge")
    parser.add_argument("--binary", default=default_bin, help="Path to Stockfish binary")
    parser.add_argument(
        "--bind",
        action="append",
        dest="binds",
        help="Address to bind (repeatable; default: 127.0.0.1)",
    )
    parser.add_argument("--port", type=int, default=9001, help="TCP port (default: 9001)")
    parser.add_argument(
        "--token",
        default=os.environ.get("STOCKFISH_SERVER_TOKEN", ""),
        help="Optional auth token (or STOCKFISH_SERVER_TOKEN env var)",
    )
    parser.add_argument("--max-sessions", type=int, default=8, help="Max concurrent Stockfish processes")
    parser.add_argument(
        "--max-threads",
        type=int,
        default=max(1, os.cpu_count() or 4),
        help="Max Threads per engine session",
    )
    parser.add_argument("--max-hash", type=int, default=1024, help="Max Hash (MB) per engine session")
    parser.add_argument("--idle-timeout", type=float, default=600.0, help="Idle disconnect timeout in seconds")
    args = parser.parse_args()

    if not os.path.isfile(args.binary) or not os.access(args.binary, os.X_OK):
        sys.exit(f"Error: Stockfish binary not found or not executable: {args.binary}")

    binds = args.binds or ["127.0.0.1"]
    cfg = Config(
        binary=args.binary,
        binds=binds,
        port=args.port,
        token=args.token.strip(),
        max_sessions=max(1, args.max_sessions),
        max_threads=max(1, args.max_threads),
        max_hash=max(16, args.max_hash),
        idle_timeout=max(30.0, args.idle_timeout),
    )
    asyncio.run(run_server(cfg))


if __name__ == "__main__":
    main()
