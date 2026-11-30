"""Wrapper tối giản cho adb."""

from __future__ import annotations

import subprocess
import time
from typing import List, Optional


class Adb:
    def __init__(self, serial: Optional[str] = None, binary: str = "adb"):
        self.binary = binary
        self.serial = serial
        self.last_stderr = ""
        self.last_returncode = 0

    def base(self) -> List[str]:
        cmd = [self.binary]
        if self.serial:
            cmd += ["-s", self.serial]
        return cmd

    def run(self, *args: str, timeout: int = 30, check: bool = False) -> str:
        cmd = self.base() + list(args)
        try:
            result = subprocess.run(
                cmd, capture_output=True, text=True, timeout=timeout, errors="ignore"
            )
        except subprocess.TimeoutExpired as exc:
            self.last_stderr = f"timeout {timeout}s"
            self.last_returncode = 124
            raise RuntimeError(
                f"adb timeout: {' '.join(cmd)} timed out after {timeout}s"
            ) from exc
        self.last_stderr = (result.stderr or "").strip()
        self.last_returncode = result.returncode
        if check and result.returncode != 0:
            raise RuntimeError(
                f"adb thất bại: {' '.join(cmd)} -> {self.last_stderr}"
            )
        return (result.stdout or "").strip()

    def shell(self, command: str, timeout: int = 30, check: bool = False) -> str:
        return self.run("shell", command, timeout=timeout, check=check)

    def devices(self) -> List[str]:
        out = self.run("devices", timeout=15)
        devices = []
        for line in out.splitlines()[1:]:
            parts = line.split()
            if len(parts) >= 2 and parts[1] == "device":
                devices.append(parts[0])
        return devices

    def state(self) -> str:
        """Trạng thái của serial hiện tại: device/offline/unauthorized/absent."""
        if not self.serial:
            return "absent"
        for line in self.run("devices", timeout=15).splitlines():
            parts = line.split()
            if parts and parts[0] == self.serial:
                return parts[1] if len(parts) > 1 else "unknown"
        return "absent"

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
        output = self.shell("wm size", timeout=15, check=True)
        parsed = self.parse_display_size(output)
        if parsed is None:
            raise RuntimeError(f"không đọc được kích thước màn hình từ `wm size`: {output!r}")
        return parsed

    @staticmethod
    def parse_display_size(output: str) -> Optional[tuple[int, int]]:
        """Override size (nếu có) được ưu tiên hơn Physical size; None nếu lỗi."""

        def parse(line: str) -> Optional[tuple[int, int]]:
            value = line.split(":", 1)[-1].strip().lower()
            try:
                w, h = value.split("x")
                return int(w), int(h)
            except ValueError:
                return None

        physical: Optional[tuple[int, int]] = None
        for line in output.splitlines():
            if "Override size:" in line:
                parsed = parse(line)
                if parsed:
                    return parsed
            if "Physical size:" in line and physical is None:
                physical = parse(line)
        return physical

    def foreground(self) -> str:
        out = self.shell("dumpsys window")
        for line in out.splitlines():
            if "mCurrentFocus=" in line:
                return line.split("mCurrentFocus=", 1)[1].strip()
        return ""

    def visible_windows(self, package: str) -> str:
        """Các cửa sổ đang thực sự hiển thị của package, kể cả khi focus thuộc app khác.

        Trên MIUI, ai.antigem có thể giữ mCurrentFocus trong khi popup FlickJoy
        vẫn đang render. Chỉ dùng mCurrentFocus sẽ bỏ sót frame hợp lệ. Cửa sổ
        đã ẩn (Home) vẫn nằm trong `dumpsys` nên phải lọc `mHasSurface`/
        `isVisible`; nếu không bot có thể bấm vào app đang bị ẩn sau đó.
        """
        out = self.shell("dumpsys window windows")
        blocks: List[List[str]] = []
        current: List[str] = []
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

    def start_app(self, package: str) -> None:
        self.shell(f"monkey -p {package} -c android.intent.category.LAUNCHER 1")

    def force_stop(self, package: str) -> None:
        self.shell(f"am force-stop {package}")

    @staticmethod
    def sleep(seconds: float) -> None:
        time.sleep(max(0.0, seconds))
