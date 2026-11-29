"""Wrapper tối giản cho adb."""

from __future__ import annotations

import subprocess
import time
from typing import List, Optional


class Adb:
    def __init__(self, serial: Optional[str] = None, binary: str = "adb"):
        self.binary = binary
        self.serial = serial

    def base(self) -> List[str]:
        cmd = [self.binary]
        if self.serial:
            cmd += ["-s", self.serial]
        return cmd

    def run(self, *args: str, timeout: int = 30, check: bool = False) -> str:
        cmd = self.base() + list(args)
        result = subprocess.run(
            cmd, capture_output=True, text=True, timeout=timeout, errors="ignore"
        )
        if check and result.returncode != 0:
            raise RuntimeError(f"adb thất bại: {' '.join(cmd)} -> {result.stderr.strip()}")
        return (result.stdout or "").strip()

    def shell(self, command: str, timeout: int = 30) -> str:
        return self.run("shell", command, timeout=timeout)

    def devices(self) -> List[str]:
        out = self.run("devices", timeout=15)
        devices = []
        for line in out.splitlines()[1:]:
            parts = line.split()
            if len(parts) >= 2 and parts[1] == "device":
                devices.append(parts[0])
        return devices

    def reverse(self, remote: str, local: str) -> None:
        """adb reverse: cổng local trên máy → socket trên thiết bị."""
        self.run("reverse", remote, local, check=True)

    def remove_reverse(self, remote: str) -> None:
        try:
            self.run("reverse", "--remove", remote)
        except Exception:
            pass

    def forward(self, local: str, remote: str) -> None:
        """adb forward: cổng local trên máy → socket trên thiết bị."""
        # Port cũ có thể còn dư sau lần chạy trước (kể cả khi --list rỗng).
        self.run("forward", "--remove", local)
        self.run("forward", local, remote, check=True)

    def remove_forward(self, local: str) -> None:
        try:
            self.run("forward", "--remove", local)
        except Exception:
            pass

    def shell_quote(self, command: str) -> str:
        """Giữ nguyên câu lệnh: adb shell nhận một arg, CLASSPATH=... được xử lý đúng.

        MIUI shelly không hỗ trợ nháy đơn quanh toàn bộ câu lệnh, và `export`
        làm ART không thấy classes.dex — vì vậy không biến đổi chuỗi.
        """
        return command

    def push(self, src: str, dst: str) -> None:
        self.run("push", src, dst, timeout=120, check=True)

    def display_size(self) -> tuple[int, int]:
        out = self.shell("wm size")
        for line in out.splitlines():
            if "Physical size:" in line or "Override size:" in line:
                value = line.split(":")[-1].strip()
                try:
                    w, h = value.lower().split("x")
                    return int(w), int(h)
                except ValueError:
                    continue
        return 1080, 2400

    def foreground(self) -> str:
        out = self.shell("dumpsys window")
        for line in out.splitlines():
            if "mCurrentFocus=" in line:
                return line.split("mCurrentFocus=", 1)[1].strip()
        return ""

    def start_app(self, package: str) -> None:
        self.shell(f"monkey -p {package} -c android.intent.category.LAUNCHER 1")

    def force_stop(self, package: str) -> None:
        self.shell(f"am force-stop {package}")

    def input_tap(self, x: int, y: int) -> None:
        """Fallback khi không dùng kênh control của scrcpy."""
        self.shell(f"input tap {x} {y}")

    @staticmethod
    def sleep(seconds: float) -> None:
        time.sleep(max(0.0, seconds))
