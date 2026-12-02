from __future__ import annotations

import json
import mimetypes
import os
import re
import time
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

from .adapters import ADAPTERS, get_adapter
from .config_store import ConfigStore
from .process_manager import ProcessManager

REPO_ROOT = Path(__file__).resolve().parents[1]
WEB_DIR = Path(__file__).resolve().parent / "web"
DATA_DIR = Path(__file__).resolve().parent / "data"
CONFIG_STORE = ConfigStore(DATA_DIR / "config.json")
PROCESS_MANAGER = ProcessManager(DATA_DIR / "state.json")


def _json_bytes(data) -> bytes:
    return json.dumps(data, ensure_ascii=False).encode("utf-8")


def _tail_lines(path: Path, n: int) -> list[str]:
    if not path.exists() or not path.is_file():
        return []
    try:
        with path.open("rb") as fh:
            fh.seek(0, os.SEEK_END)
            size = fh.tell()
            block = 8192
            data = b""
            while size > 0 and data.count(b"\n") <= n + 1:
                read_size = min(block, size)
                size -= read_size
                fh.seek(size)
                data = fh.read(read_size) + data
        lines = data.decode("utf-8", errors="ignore").splitlines()
        return lines[-n:]
    except Exception:
        return []


def _last_action(lines: list[str]) -> str:
    for line in reversed(lines):
        m = re.search(r"ACTION\s+\S+\s+\([^)]+\)\s+\S+\s+(\S+)", line)
        if m:
            return m.group(1)
        if "ACTION" in line:
            return line.strip()[-120:]
    return ""


def _list_files(dir_path: Path | None, limit: int = 50) -> list[dict]:
    if not dir_path or not dir_path.exists() or not dir_path.is_dir():
        return []
    items = []
    for p in dir_path.iterdir():
        if not p.is_file():
            continue
        try:
            st = p.stat()
        except Exception:
            continue
        items.append({
            "name": p.name,
            "size": st.st_size,
            "mtime": int(st.st_mtime),
        })
    items.sort(key=lambda x: x["mtime"], reverse=True)
    return items[:limit]


def _safe_file(dir_path: Path | None, name: str) -> Path | None:
    if not dir_path:
        return None
    if not name or "/" in name or "\\" in name or ".." in name:
        return None
    p = (dir_path / name).resolve()
    base = dir_path.resolve()
    if base not in p.parents and p != base:
        return None
    if not p.exists() or not p.is_file():
        return None
    return p


def bot_payload(adapter) -> dict:
    cfg = CONFIG_STORE.get(adapter.id, adapter.default_config())
    cfg = adapter.sanitize_config(cfg)
    st = PROCESS_MANAGER.status(adapter.id)
    log_lines = _tail_lines(adapter.log_path(REPO_ROOT), 40)
    last_action = _last_action(log_lines)
    return {
        "id": adapter.id,
        "name": adapter.name,
        "description": adapter.description,
        "package": adapter.package,
        "status": st,
        "config": cfg,
        "config_schema": adapter.config_schema(),
        "last_action": last_action,
        "paths": {
            "log": str(adapter.log_path(REPO_ROOT)),
            "dumps": str(adapter.dumps_dir(REPO_ROOT) or ""),
            "logcat": str(adapter.logcat_dir(REPO_ROOT) or ""),
        },
    }


class Handler(BaseHTTPRequestHandler):
    server_version = "BotManager/0.1"

    def log_message(self, fmt, *args):
        # keep console quiet; dashboard has its own logs
        return

    def _send(self, status: int, body: bytes, content_type: str = "application/json; charset=utf-8"):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def _send_json(self, status: int, data):
        self._send(status, _json_bytes(data))

    def _send_error_json(self, status: int, message: str):
        self._send_json(status, {"error": message})

    def _read_json(self):
        length = int(self.headers.get("Content-Length", "0") or "0")
        raw = self.rfile.read(length) if length > 0 else b"{}"
        if not raw:
            return {}
        return json.loads(raw.decode("utf-8"))

    def _serve_static(self, path: str):
        rel = path.lstrip("/") or "index.html"
        target = (WEB_DIR / rel).resolve()
        if WEB_DIR.resolve() not in target.parents and target != WEB_DIR.resolve():
            self._send_error_json(HTTPStatus.FORBIDDEN, "forbidden")
            return
        if target.is_dir():
            target = target / "index.html"
        if not target.exists() or not target.is_file():
            self._send_error_json(HTTPStatus.NOT_FOUND, "not found")
            return
        ctype = mimetypes.guess_type(str(target))[0] or "application/octet-stream"
        data = target.read_bytes()
        self._send(HTTPStatus.OK, data, f"{ctype}; charset=utf-8" if ctype.startswith("text/") or ctype == "application/javascript" else ctype)

    def do_GET(self):
        parsed = urlparse(self.path)
        path = parsed.path
        qs = parse_qs(parsed.query)

        if path == "/api/bots":
            self._send_json(HTTPStatus.OK, {"bots": [bot_payload(a) for a in ADAPTERS]})
            return

        m = re.fullmatch(r"/api/bots/([^/]+)/config", path)
        if m:
            adapter = get_adapter(m.group(1))
            if not adapter:
                self._send_error_json(HTTPStatus.NOT_FOUND, "bot not found")
                return
            cfg = adapter.sanitize_config(CONFIG_STORE.get(adapter.id, adapter.default_config()))
            self._send_json(HTTPStatus.OK, {"id": adapter.id, "config": cfg, "schema": adapter.config_schema()})
            return

        m = re.fullmatch(r"/api/bots/([^/]+)/logs", path)
        if m:
            adapter = get_adapter(m.group(1))
            if not adapter:
                self._send_error_json(HTTPStatus.NOT_FOUND, "bot not found")
                return
            tail = max(10, min(2000, int((qs.get("tail") or ["200"])[0])))
            kind = (qs.get("kind") or ["bot"])[0]
            if kind == "run":
                st = PROCESS_MANAGER.status(adapter.id)
                log_path = Path(st.get("run_log") or "")
            else:
                log_path = adapter.log_path(REPO_ROOT)
            lines = _tail_lines(log_path, tail)
            self._send_json(HTTPStatus.OK, {
                "id": adapter.id,
                "kind": kind,
                "path": str(log_path),
                "tail": tail,
                "lines": lines,
                "last_action": _last_action(lines),
            })
            return

        m = re.fullmatch(r"/api/bots/([^/]+)/files", path)
        if m:
            adapter = get_adapter(m.group(1))
            if not adapter:
                self._send_error_json(HTTPStatus.NOT_FOUND, "bot not found")
                return
            kind = (qs.get("kind") or ["dumps"])[0]
            dir_path = adapter.dumps_dir(REPO_ROOT) if kind == "dumps" else adapter.logcat_dir(REPO_ROOT)
            self._send_json(HTTPStatus.OK, {
                "id": adapter.id,
                "kind": kind,
                "path": str(dir_path or ""),
                "files": _list_files(dir_path),
            })
            return

        m = re.fullmatch(r"/api/bots/([^/]+)/file", path)
        if m:
            adapter = get_adapter(m.group(1))
            if not adapter:
                self._send_error_json(HTTPStatus.NOT_FOUND, "bot not found")
                return
            kind = (qs.get("kind") or ["dumps"])[0]
            name = (qs.get("name") or [""])[0]
            dir_path = adapter.dumps_dir(REPO_ROOT) if kind == "dumps" else adapter.logcat_dir(REPO_ROOT)
            fp = _safe_file(dir_path, name)
            if not fp:
                self._send_error_json(HTTPStatus.NOT_FOUND, "file not found")
                return
            data = fp.read_bytes()
            if len(data) > 2_000_000:
                data = data[:2_000_000] + b"\n\n...[truncated]..."
            ctype = "text/plain; charset=utf-8"
            self._send(HTTPStatus.OK, data, ctype)
            return

        if path == "/api/health":
            self._send_json(HTTPStatus.OK, {"ok": True, "time": time.time()})
            return

        if path.startswith("/api/"):
            self._send_error_json(HTTPStatus.NOT_FOUND, "not found")
            return

        self._serve_static(path)

    def do_PUT(self):
        parsed = urlparse(self.path)
        m = re.fullmatch(r"/api/bots/([^/]+)/config", parsed.path)
        if not m:
            self._send_error_json(HTTPStatus.NOT_FOUND, "not found")
            return
        adapter = get_adapter(m.group(1))
        if not adapter:
            self._send_error_json(HTTPStatus.NOT_FOUND, "bot not found")
            return
        try:
            body = self._read_json()
            cfg = adapter.sanitize_config(body.get("config") or body)
            CONFIG_STORE.set(adapter.id, cfg)
            self._send_json(HTTPStatus.OK, {"id": adapter.id, "config": cfg})
        except Exception as exc:
            self._send_error_json(HTTPStatus.BAD_REQUEST, str(exc))

    def do_POST(self):
        parsed = urlparse(self.path)
        m = re.fullmatch(r"/api/bots/([^/]+)/(start|stop|restart)", parsed.path)
        if not m:
            self._send_error_json(HTTPStatus.NOT_FOUND, "not found")
            return
        bot_id, action = m.group(1), m.group(2)
        adapter = get_adapter(bot_id)
        if not adapter:
            self._send_error_json(HTTPStatus.NOT_FOUND, "bot not found")
            return
        try:
            if action in ("start", "restart"):
                try:
                    body = self._read_json()
                except Exception:
                    body = {}
                if isinstance(body, dict) and "config" in body:
                    cfg = adapter.sanitize_config(body.get("config") or {})
                    CONFIG_STORE.set(adapter.id, cfg)
                else:
                    cfg = adapter.sanitize_config(CONFIG_STORE.get(adapter.id, adapter.default_config()))
                if action == "restart":
                    PROCESS_MANAGER.stop(adapter.id)
                cmd = adapter.build_command(cfg, REPO_ROOT)
                run_log = DATA_DIR / f"{adapter.id}.run.log"
                st = PROCESS_MANAGER.start(adapter.id, cmd, REPO_ROOT, run_log)
            else:
                st = PROCESS_MANAGER.stop(adapter.id)
            self._send_json(HTTPStatus.OK, {"id": adapter.id, "action": action, "status": st, "bot": bot_payload(adapter)})
        except Exception as exc:
            self._send_error_json(HTTPStatus.INTERNAL_SERVER_ERROR, str(exc))


def serve(host: str = "127.0.0.1", port: int = 8765):
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    server = ThreadingHTTPServer((host, port), Handler)
    print(f"[dashboard] http://{host}:{port}")
    print(f"[dashboard] repo={REPO_ROOT}")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
