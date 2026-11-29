"""Client scrcpy tối giản: nhận H264, decode bằng ffmpeg/OpenCV, gửi touch qua control socket.

Không dùng Accessibility Service. Giao thức theo scrcpy v5:
- 64 byte đầu tiên trên video socket là tên thiết bị.
- send_frame_meta=false / send_stream_meta=false để video socket chứa raw Annex-B H264.
- control message INJECT_TOUCH_EVENT: type=2 (32 byte).
"""

from __future__ import annotations

import os
import socket
import subprocess
import threading
import time
import urllib.request
from typing import Optional

import imageio_ffmpeg
import numpy as np

from .adb import Adb

SERVER_VERSION = "5.0.1"
SERVER_URL = (
    "https://github.com/Genymobile/scrcpy/releases/download/"
    f"v{SERVER_VERSION}/scrcpy-server-v{SERVER_VERSION}"
)
DEVICE_SERVER_PATH = "/data/local/tmp/stealth-scrcpy-server.jar"
LOCAL_PORT = 27183
REMOTE_FORWARD = f"tcp:{LOCAL_PORT}"
ABSTRACT_NAME = "localabstract:scrcpy"

# Control message types
TYPE_BACK_OR_SCREEN_ON = 4
TYPE_INJECT_TOUCH_EVENT = 2
ACTION_DOWN, ACTION_UP, ACTION_MOVE = 0, 1, 2
POINTER_GENERIC_FINGER = (1 << 64) - 2  # -2 dạng unsigned 64-bit
PRESSURE_ONE = 0xFFFF


def _scaled_size(width: int, height: int, max_size: int) -> tuple[int, int]:
    scale = min(1.0, max_size / max(1, width))
    w, h = int(width * scale), int(height * scale)
    w -= w % 2
    h -= h % 2
    return max(2, w), max(2, h)


class ScrcpyClient:
    def __init__(
        self,
        adb: Adb,
        max_size: int = 960,
        bit_rate: int = 2_000_000,
        max_fps: int = 24,
        server_jar: Optional[str] = None,
    ):
        self.adb = adb
        self.max_size = max_size
        self.bit_rate = bit_rate
        self.max_fps = max_fps
        self.server_jar = server_jar or self._default_server_path()

        self._listener: Optional[socket.socket] = None
        self._video: Optional[socket.socket] = None
        self._control: Optional[socket.socket] = None
        self._server_proc: Optional[subprocess.Popen] = None
        self._ffmpeg: Optional[subprocess.Popen] = None
        self._threads: list[threading.Thread] = []
        self._stop = threading.Event()
        self._lock = threading.Lock()
        self._latest: Optional[np.ndarray] = None
        self._frame_size = 0
        self.width = 0
        self.height = 0
        self.device_name = ""
        self.frames_received = 0

    @staticmethod
    def _default_server_path() -> str:
        cache = os.path.join(os.path.expanduser("~"), ".cache", "stealth_bot")
        os.makedirs(cache, exist_ok=True)
        return os.path.join(cache, f"scrcpy-server-v{SERVER_VERSION}.jar")

    def _ensure_server(self) -> None:
        if not os.path.exists(self.server_jar) or os.path.getsize(self.server_jar) < 100_000:
            print(f"[scrcpy] Tải scrcpy-server v{SERVER_VERSION}…")
            os.makedirs(os.path.dirname(self.server_jar), exist_ok=True)
            urllib.request.urlretrieve(SERVER_URL, self.server_jar)
        self.adb.push(self.server_jar, DEVICE_SERVER_PATH)

    def start(self) -> None:
        self._ensure_server()
        self.adb.remove_reverse(REMOTE_FORWARD)
        self.adb.reverse(REMOTE_FORWARD, ABSTRACT_NAME)

        display_w, display_h = self.adb.display_size()
        self.width, self.height = _scaled_size(display_w, display_h, self.max_size)
        self._frame_size = self.width * self.height * 3

        self._listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self._listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self._listener.bind(("127.0.0.1", LOCAL_PORT))
        self._listener.listen(4)
        self._listener.settimeout(30)

        cmd = self.adb.base() + [
            "shell",
            f"CLASSPATH={DEVICE_SERVER_PATH}",
            "app_process",
            "/",
            "com.genymobile.scrcpy.Server",
            SERVER_VERSION,
            "scid=-1",
            "audio=false",
            "control=true",
            f"max_size={self.max_size}",
            f"video_bit_rate={self.bit_rate}",
            f"max_fps={self.max_fps}",
            "send_frame_meta=false",
            "send_stream_meta=false",
        ]
        print("[scrcpy] Khởi động server trên thiết bị…")
        self._server_proc = subprocess.Popen(
            cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True
        )

        # Scrcpy mở video socket trước, rồi control socket (audio=false).
        self._video, _ = self._listener.accept()
        self._control, _ = self._listener.accept()
        self._video.settimeout(None)
        self._control.settimeout(None)

        name_bytes = self._recv_exact(self._video, 64)
        self.device_name = name_bytes.split(b"\x00", 1)[0].decode("utf-8", "ignore")
        print(f"[scrcpy] Kết nối: {self.device_name}, {self.width}x{self.height}")

        self._start_decoder()
        self._control_lock = threading.Lock()

    @staticmethod
    def _recv_exact(sock: socket.socket, count: int) -> bytes:
        data = bytearray()
        while len(data) < count:
            chunk = sock.recv(count - len(data))
            if not chunk:
                raise ConnectionError("scrcpy socket đóng sớm")
            data.extend(chunk)
        return bytes(data)

    def _start_decoder(self) -> None:
        ffmpeg = imageio_ffmpeg.get_ffmpeg_exe()
        self._ffmpeg = subprocess.Popen(
            [
                ffmpeg,
                "-hide_banner", "-loglevel", "error",
                "-f", "h264",
                "-analyzeduration", "1000000",
                "-probesize", "2000000",
                "-i", "pipe:0",
                "-vf", f"scale={self.width}:{self.height}:flags=fast_bilinear",
                "-f", "rawvideo",
                "-pix_fmt", "bgr24",
                "pipe:1",
            ],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            bufsize=0,
        )

        def pump() -> None:
            try:
                while not self._stop.is_set() and self._video and self._ffmpeg:
                    data = self._video.recv(65536)
                    if not data:
                        break
                    self._ffmpeg.stdin.write(data)
            except (BrokenPipeError, OSError, ConnectionError):
                pass

        def grab() -> None:
            try:
                while not self._stop.is_set() and self._ffmpeg:
                    buf = self._recv_stream(self._ffmpeg.stdout, self._frame_size)
                    if buf is None:
                        break
                    frame = np.frombuffer(buf, dtype=np.uint8).reshape(
                        (self.height, self.width, 3)
                    )
                    with self._lock:
                        self._latest = frame.copy()
                        self.frames_received += 1
            except Exception as exc:  # pragma: no cover
                print(f"[scrcpy] decode dừng: {exc}")

        for target in (pump, grab):
            thread = threading.Thread(target=target, daemon=True)
            thread.start()
            self._threads.append(thread)

    @staticmethod
    def _recv_stream(stream, count: int) -> Optional[bytes]:
        chunks = []
        remaining = count
        while remaining > 0:
            chunk = stream.read(remaining)
            if not chunk:
                return None
            chunks.append(chunk)
            remaining -= len(chunk)
        return b"".join(chunks)

    def latest_frame(self) -> Optional[np.ndarray]:
        with self._lock:
            return None if self._latest is None else self._latest.copy()

    # ---------------- control ----------------

    def _send(self, payload: bytes) -> None:
        if not self._control:
            return
        with self._control_lock:
            try:
                self._control.sendall(payload)
            except OSError as exc:
                print(f"[scrcpy] gửi lệnh lỗi: {exc}")

    @staticmethod
    def _touch_message(action: int, x: int, y: int, buttons: int) -> bytes:
        msg = bytearray(32)
        msg[0] = TYPE_INJECT_TOUCH_EVENT
        msg[1] = action
        msg[2:10] = POINTER_GENERIC_FINGER.to_bytes(8, "big")
        msg[10:14] = int(x).to_bytes(4, "big", signed=True)
        msg[14:18] = int(y).to_bytes(4, "big", signed=True)
        # 18:22 là Position.screenWidth/screenHeight, ghi ở `_touch()`.
        msg[22:24] = PRESSURE_ONE.to_bytes(2, "big")
        msg[24:28] = (0).to_bytes(4, "big")
        msg[28:32] = int(buttons).to_bytes(4, "big")
        return bytes(msg)

    def _touch(self, action: int, x: int, y: int, buttons: int = 0) -> bytes:
        msg = bytearray(self._touch_message(action, x, y, buttons))
        msg[18:20] = self.width.to_bytes(2, "big")
        msg[20:22] = self.height.to_bytes(2, "big")
        return bytes(msg)

    def tap(self, x: int, y: int, hold_ms: int = 70) -> None:
        x = int(max(0, min(self.width - 1, x)))
        y = int(max(0, min(self.height - 1, y)))
        self._send(self._touch(ACTION_DOWN, x, y, buttons=1))
        time.sleep(max(0.02, hold_ms / 1000.0))
        self._send(self._touch(ACTION_UP, x, y, buttons=0))

    def swipe(self, x1: int, y1: int, x2: int, y2: int, duration_ms: int = 320, steps: int = 10) -> None:
        self._send(self._touch(ACTION_DOWN, int(x1), int(y1), buttons=1))
        for i in range(1, steps + 1):
            ratio = i / steps
            x = x1 + (x2 - x1) * ratio
            y = y1 + (y2 - y1) * ratio
            self._send(self._touch(ACTION_MOVE, int(x), int(y), buttons=1))
            time.sleep(max(0.01, duration_ms / 1000.0 / steps))
        self._send(self._touch(ACTION_UP, int(x2), int(y2), buttons=0))

    def back(self) -> None:
        self._send(bytes([TYPE_BACK_OR_SCREEN_ON, 0]))

    def close(self) -> None:
        self._stop.set()
        for sock in (self._video, self._control, self._listener):
            try:
                sock.close() if sock else None
            except Exception:
                pass
        if self._ffmpeg:
            for pipe in (self._ffmpeg.stdin, self._ffmpeg.stdout, self._ffmpeg.stderr):
                try:
                    pipe.close() if pipe else None
                except Exception:
                    pass
            try:
                self._ffmpeg.wait(timeout=5)
            except Exception:
                self._ffmpeg.kill()
        if self._server_proc:
            try:
                self._server_proc.terminate()
                self._server_proc.wait(timeout=5)
            except Exception:
                self._server_proc.kill()
        self.adb.remove_reverse(REMOTE_FORWARD)
