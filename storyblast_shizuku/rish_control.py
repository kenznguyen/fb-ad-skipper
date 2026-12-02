"""Điều khiển thiết bị qua Shizuku (rish). Không dùng adb forward/scrcpy."""

from __future__ import annotations

import subprocess
import time
from typing import Optional, Tuple


def _rish(cmd: str, timeout: int = 30) -> str:
    """Chạy lệnh shell qua rish, trả stdout."""
    try:
        result = subprocess.run(
            ["rish", "-c", cmd],
            capture_output=True,
            text=True,
            timeout=timeout,
            errors="ignore",
        )
        return (result.stdout or "").strip()
    except subprocess.TimeoutExpired:
        return ""
    except Exception:
        return ""


class ShizukuControl:
    """Wrapper điều khiển thiết bị qua Shizuku."""

    def __init__(self, debug: bool = False):
        self.debug = debug
        self._display_size: Optional[Tuple[int, int]] = None

    def display_size(self) -> Tuple[int, int]:
        """Đọc kích thước màn hình qua wm size."""
        if self._display_size is not None:
            return self._display_size
        out = _rish("wm size", timeout=15)
        for line in out.splitlines():
            if "Override size:" in line or "Physical size:" in line:
                value = line.split(":", 1)[-1].strip().lower()
                try:
                    w, h = value.split("x")
                    self._display_size = (int(w), int(h))
                    return self._display_size
                except ValueError:
                    continue
        # Fallback
        self._display_size = (1080, 2400)
        return self._display_size

    def tap(self, x: int, y: int) -> bool:
        """Tap tại (x, y) qua input."""
        out = _rish(f"input tap {x} {y}", timeout=10)
        if self.debug:
            print(f"[rish] tap ({x},{y}) -> {out!r}")
        return True

    def back(self) -> bool:
        """Gửi phím BACK."""
        out = _rish("input keyevent KEYCODE_BACK", timeout=10)
        if self.debug:
            print(f"[rish] back -> {out!r}")
        return True

    def dump_ui(self, path: str = "/sdcard/stealth_sb_ui.xml") -> str:
        """Chạy uiautomator dump và trả XML."""
        _rish(f"rm -f {path}", timeout=5)
        _rish(f"uiautomator dump {path}", timeout=45)
        out = _rish(f"cat {path}", timeout=15)
        return out

    def foreground(self) -> str:
        """Đọc foreground activity."""
        out = _rish("dumpsys window", timeout=15)
        for line in out.splitlines():
            if "mCurrentFocus=" in line:
                return line.split("mCurrentFocus=", 1)[1].strip()
        return ""

    def visible_windows(self, package: str) -> str:
        """Các cửa sổ đang hiển thị của package."""
        out = _rish("dumpsys window windows", timeout=15)
        blocks = []
        current = []
        for line in out.splitlines():
            if "Window{" in line:
                if current:
                    blocks.append(current)
                current = [line]
            elif current:
                current.append(line)
        if current:
            blocks.append(current)
        visible = []
        for block in blocks:
            header = block[0]
            if package not in header:
                continue
            body = "\n".join(block[1:])
            if "mHasSurface=true" in body or "isVisible=true" in body:
                visible.append(header.strip())
        return "\n".join(visible)

    def force_stop(self, package: str) -> None:
        _rish(f"am force-stop {package}", timeout=15)

    def start_app(self, package: str) -> None:
        _rish(f"monkey -p {package} -c android.intent.category.LAUNCHER 1", timeout=15)

    def sleep(self, seconds: float) -> None:
        time.sleep(seconds)