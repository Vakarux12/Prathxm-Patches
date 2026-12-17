# Remote Stockfish UCI Server

Lightweight Python 3 asyncio TCP bridge that spawns a Stockfish subprocess per connection and speaks standard line-delimited UCI.

## Requirements
- Python 3.10+ (stdlib only, no pip packages)
- A `stockfish` binary (e.g. official Stockfish 19 installed at `~/.local/bin/stockfish`)

## Usage

```bash
python3 stockfish_uci_server.py \
  --binary ~/.local/bin/stockfish \
  --bind 127.0.0.1 --bind 100.66.239.72 \
  --port 9001 \
  --max-sessions 8 \
  --max-threads 4 \
  --max-hash 1024
```

Optional authentication (recommended if exposing beyond a private Tailscale/LAN interface):

```bash
STOCKFISH_SERVER_TOKEN="your-secret-token" python3 stockfish_uci_server.py --bind 0.0.0.0 --port 9001
```

## Protocol
- Plain TCP with `TCP_NODELAY`.
- If `--token` / `STOCKFISH_SERVER_TOKEN` is set, the client sends `AUTH <token>\n` as its first line and receives `AUTHOK\n` (or `AUTHERR\n` followed by disconnect).
- All subsequent lines are standard UCI (`uci`, `setoption`, `isready`, `ucinewgame`, `position`, `go`, `stop`, `quit`).
- `Threads` and `Hash` options are clamped to `--max-threads` and `--max-hash`; filesystem-touching UCI options (`Debug Log File`, `EvalFile`, `SyzygyPath`) are blocked.
