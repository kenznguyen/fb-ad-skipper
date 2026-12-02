from __future__ import annotations

import json
import os
import signal
import subprocess
import time
from pathlib import Path
from typing import Any


class ProcessManager:
    def __init__(self, state_path: Path):
        self.state_path = state_path
        self.state_path.parent.mkdir(parents=True, exist_ok=True)
        self._procs: dict[str, subprocess.Popen] = {}
        self._meta: dict[str, dict[str, Any]] = {}
        self._load()

    def _load(self) -> None:
        if not self.state_path.exists():
            return
        try:
            data = json.loads(self.state_path.read_text(encoding="utf-8"))
        except Exception:
            return
        if isinstance(data, dict):
            self._meta = {k: v for k, v in data.items() if isinstance(v, dict)}

    def _save(self) -> None:
        tmp = self.state_path.with_suffix(".tmp")
        tmp.write_text(json.dumps(self._meta, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        tmp.replace(self.state_path)

    def _pid_alive(self, pid: int) -> bool:
        if pid <= 0:
            return False
        try:
            os.kill(pid, 0)
        except ProcessLookupError:
            return False
        except PermissionError:
            return True
        except Exception:
            return False
        # Extra check: zombie
        stat = Path(f"/proc/{pid}/stat")
        if stat.exists():
            try:
                parts = stat.read_text(errors="ignore").split()
                if len(parts) > 2 and parts[2] == "Z":
                    return False
            except Exception:
                pass
        return True

    def _cmdline(self, pid: int) -> str:
        p = Path(f"/proc/{pid}/cmdline")
        if not p.exists():
            return ""
        try:
            return p.read_bytes().replace(b"\x00", b" ").decode(errors="ignore").strip()
        except Exception:
            return ""

    def _managed_alive(self, bot_id: str) -> bool:
        meta = self._meta.get(bot_id) or {}
        pid = int(meta.get("pid") or 0)
        if not self._pid_alive(pid):
            return False
        expected = str(meta.get("command_marker") or "")
        if expected:
            cmd = self._cmdline(pid)
            if cmd and expected not in cmd:
                return False
        return True

    def status(self, bot_id: str) -> dict[str, Any]:
        meta = self._meta.get(bot_id) or {}
        pid = int(meta.get("pid") or 0)
        proc = self._procs.get(bot_id)
        running = False
        if proc is not None:
            running = proc.poll() is None
            if not running:
                self._procs.pop(bot_id, None)
        if not running:
            running = self._managed_alive(bot_id)
        if not running and pid:
            meta = {**meta, "pid": 0, "stopped_at": time.time()}
            self._meta[bot_id] = meta
            self._save()
            pid = 0
        started_at = float(meta.get("started_at") or 0)
        uptime = int(time.time() - started_at) if running and started_at else 0
        return {
            "running": running,
            "pid": pid if running else 0,
            "started_at": started_at if running else 0,
            "stopped_at": float(meta.get("stopped_at") or 0),
            "uptime": uptime,
            "exit_code": meta.get("exit_code"),
            "command": meta.get("command") or [],
            "run_log": meta.get("run_log") or "",
        }

    def start(self, bot_id: str, command: list[str], cwd: Path, run_log: Path) -> dict[str, Any]:
        st = self.status(bot_id)
        if st["running"]:
            return st
        run_log.parent.mkdir(parents=True, exist_ok=True)
        fh = open(run_log, "ab", buffering=0)
        try:
            proc = subprocess.Popen(
                command,
                cwd=str(cwd),
                stdout=fh,
                stderr=subprocess.STDOUT,
                start_new_session=True,
                env={**os.environ, "PYTHONUNBUFFERED": "1"},
            )
        finally:
            try:
                fh.close()
            except Exception:
                pass
        marker = next((c for c in command if "storyblast_shizuku" in c or bot_id in c), command[-1] if command else "")
        self._procs[bot_id] = proc
        self._meta[bot_id] = {
            "pid": proc.pid,
            "started_at": time.time(),
            "stopped_at": 0,
            "exit_code": None,
            "command": command,
            "command_marker": marker,
            "run_log": str(run_log),
        }
        self._save()
        return self.status(bot_id)

    def stop(self, bot_id: str, timeout: float = 5.0) -> dict[str, Any]:
        meta = self._meta.get(bot_id) or {}
        pid = int(meta.get("pid") or 0)
        proc = self._procs.get(bot_id)
        if proc is not None and proc.poll() is None:
            pid = proc.pid
        if pid <= 0 or not self._pid_alive(pid):
            self._meta[bot_id] = {**meta, "pid": 0, "stopped_at": time.time()}
            self._procs.pop(bot_id, None)
            self._save()
            return self.status(bot_id)

        try:
            os.killpg(pid, signal.SIGTERM)
        except Exception:
            try:
                os.kill(pid, signal.SIGTERM)
            except Exception:
                pass

        deadline = time.time() + timeout
        while time.time() < deadline:
            if not self._pid_alive(pid):
                break
            time.sleep(0.2)

        if self._pid_alive(pid):
            try:
                os.killpg(pid, signal.SIGKILL)
            except Exception:
                try:
                    os.kill(pid, signal.SIGKILL)
                except Exception:
                    pass

        exit_code = None
        if proc is not None:
            try:
                exit_code = proc.wait(timeout=1)
            except Exception:
                exit_code = proc.poll()
        self._procs.pop(bot_id, None)
        self._meta[bot_id] = {**meta, "pid": 0, "stopped_at": time.time(), "exit_code": exit_code}
        self._save()
        return self.status(bot_id)
