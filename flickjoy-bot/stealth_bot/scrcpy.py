"""Client scrcpy tối giản: nhận H264, decode bằng ffmpeg, gửi touch qua control socket.

Không dùng Accessibility Service. Giao thức theo scrcpy v5:
- 64 byte đầu tiên trên video socket là tên thiết bị.
- send_frame_meta=false / send_stream_meta=false để video socket chứa raw Annex-B H264.
- control message INJECT_TOUCH_EVENT: type=2 (32 byte).
"""

from __future__ import annotations

import hashlib
import os
import shutil
import socket
import subprocess
import threading
import time
import urllib.request
from typing import Optional

import numpy as np

from .adb import Adb

SERVER_VERSION = "5.0.1"
SERVER_URL = (
    "https://github.com/Genymobile/scrcpy/releases/download/"
    f"v{SERVER_VERSION}/scrcpy-server-v{SERVER_VERSION}"
)
# SHA-256 của đúng file release v5.0.1. Kiểm trước khi push để proxy/mirror
# hoặc cache hỏng không đưa mã lạ vào `app_process` trên điện thoại.
SERVER_SHA256 = "764eb6f79811d5211fe9df341120882ba9994c7a61b897d7bf3fb662e53bc536"
DEVICE_SERVER_PATH = "/data/local/tmp/stealth-scrcpy-server.jar"
LOCAL_PORT = 27183
LOCAL_FORWARD = f"tcp:{LOCAL_PORT}"
ABSTRACT_NAME = "localabstract:scrcpy"
# scrcpy v5: server chủ động connect ngược về client qua adb forward.
TUNNEL_ENABLE = "1"

# Control message types
TYPE_BACK_OR_SCREEN_ON = 4
TYPE_INJECT_TOUCH_EVENT = 2
ACTION_DOWN, ACTION_UP, ACTION_MOVE = 0, 1, 2
# scrcpy dùng VIRTUAL_FINGER (-3) cho tap chuột giả; server ép buttons=0
# với mọi touch, nên dùng -3 + buttons=0 để khớp client chính chủ.
POINTER_VIRTUAL_FINGER = (1 << 64) - 3  # -3 dạng unsigned 64-bit
PRESSURE_ONE = 0xFFFF


def _scaled_size(width: int, height: int, max_size: int) -> tuple[int, int]:
    # scrcpy giới hạn cạnh DÀI, không phải chiều ngang. Server encode theo kích
    # thước này; nếu client ghi screen size khác, server bỏ qua mọi touch event.
    scale = min(1.0, max_size / max(1, width, height))
    w, h = int(width * scale), int(height * scale)
    w -= w % 2
    h -= h % 2
    return max(2, w), max(2, h)


def _sha256(path: str) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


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

        self._video: Optional[socket.socket] = None
        self._control: Optional[socket.socket] = None
        self._server_proc: Optional[subprocess.Popen] = None
        self._ffmpeg: Optional[subprocess.Popen] = None
        self._threads: list[threading.Thread] = []
        self._stop = threading.Event()
        self._lock = threading.Lock()
        self._control_lock = threading.Lock()
        self._connected = threading.Event()
        self._latest: Optional[np.ndarray] = None
        self._frame_size = 0
        self.width = 0
        self.height = 0
        # Kích thước thật của thiết bị (trước khi scrcpy scale). UI dump trả
        # bounds theo hệ này, không theo frame đã scale.
        self.display_width = 0
        self.display_height = 0
        self.device_name = ""
        self.frames_received = 0
        self._server_log: list[str] = []
        self.ffmpeg_stderr: list[str] = []

    @staticmethod
    def _default_server_path() -> str:
        cache = os.path.join(os.path.expanduser("~"), ".cache", "stealth_bot")
        os.makedirs(cache, exist_ok=True)
        return os.path.join(cache, f"scrcpy-server-v{SERVER_VERSION}.jar")

    def _ensure_server(self) -> None:
        if (
            os.path.exists(self.server_jar)
            and os.path.getsize(self.server_jar) >= 100_000
        ):
            if _sha256(self.server_jar) == SERVER_SHA256:
                self.adb.push(self.server_jar, DEVICE_SERVER_PATH)
                return
            print("[scrcpy] cache server sai SHA-256, tải lại")
            try:
                os.remove(self.server_jar)
            except OSError:
                pass

        print(f"[scrcpy] Tải scrcpy-server v{SERVER_VERSION}…")
        folder = os.path.dirname(self.server_jar)
        if folder:
            os.makedirs(folder, exist_ok=True)
        part = self.server_jar + ".part"
        try:
            urllib.request.urlretrieve(SERVER_URL, part)
            actual = _sha256(part)
            if actual != SERVER_SHA256:
                raise RuntimeError(
                    f"scrcpy-server tải về sai SHA-256: {actual} "
                    f"(mong đợi {SERVER_SHA256})"
                )
            os.replace(part, self.server_jar)
        finally:
            try:
                os.remove(part)
            except OSError:
                pass
        self.adb.push(self.server_jar, DEVICE_SERVER_PATH)

    def _kill_server(self) -> None:
        proc = self._server_proc
        if not proc:
            return
        try:
            proc.terminate()
            proc.wait(timeout=4)
        except Exception:
            try:
                proc.kill()
            except Exception:
                pass
        self._server_proc = None

    def start(self) -> None:
        if self.adb.serial:
            state = self.adb.state()
            if state != "device":
                raise RuntimeError(f"adb {self.adb.serial} đang ở trạng thái {state}")
        display_w, display_h = self.adb.display_size()
        self.display_width, self.display_height = display_w, display_h
        self.width, self.height = _scaled_size(display_w, display_h, self.max_size)
        self._frame_size = self.width * self.height * 3

        shell = (
            f"CLASSPATH={DEVICE_SERVER_PATH} app_process / com.genymobile.scrcpy.Server "
            + " ".join([
                SERVER_VERSION,
                "scid=-1",
                "audio=false",
                "control=true",
                "tunnel_forward=true",
                f"max_size={self.max_size}",
                f"video_bit_rate={self.bit_rate}",
                f"max_fps={self.max_fps}",
                "send_frame_meta=false",
                "send_stream_meta=false",
                "send_dummy_byte=false",
            ])
        )

        last_error: Exception | None = None
        for attempt in range(1, 4):
            try:
                # Mỗi lần thử push lại vì scrcpy CleanUp xoá jar sau khi server thoát.
                self._ensure_server()
                self.adb.remove_forward(LOCAL_FORWARD)
                self.adb.remove_reverse(LOCAL_FORWARD)
                # tunnel_forward=true: server listen trên localabstract:scrcpy,
                # adb forward chuyển cổng local tới socket đó; client connect vào cổng local.
                self.adb.forward(LOCAL_FORWARD, ABSTRACT_NAME)

                self._server_log = []
                print(
                    f"[scrcpy] Khởi động server trên thiết bị… (lần {attempt})"
                )
                self._server_proc = subprocess.Popen(
                    self.adb.base() + ["shell", self.adb.shell_quote(shell)],
                    stdout=subprocess.PIPE,
                    stderr=subprocess.STDOUT,
                    text=True,
                )

                def drain_server_log() -> None:
                    proc = self._server_proc
                    if not proc or not proc.stdout:
                        return
                    for line in proc.stdout:
                        self._server_log.append(line.rstrip())
                        if len(self._server_log) > 200:
                            self._server_log.pop(0)

                threading.Thread(target=drain_server_log, daemon=True).start()
                # Đợi server khởi tạo LocalServerSocket/MediaProjection; nếu connect
                # quá sớm, adb forward trả socket đã đóng ngay (EOF).
                time.sleep(1.0 + attempt * 0.3)

                def connect() -> socket.socket:
                    deadline = time.monotonic() + 30
                    while time.monotonic() < deadline:
                        try:
                            sock = socket.create_connection(
                                ("127.0.0.1", LOCAL_PORT), timeout=5
                            )
                            # Chỉ giới hạn timeout lúc handshake; sau đó video
                            # socket cần chặn vô hạn để đọc stream H264 liên tục.
                            sock.settimeout(15)
                            return sock
                        except OSError:
                            if self._server_proc and self._server_proc.poll() is not None:
                                raise RuntimeError("scrcpy server thoát sớm")
                            time.sleep(0.1)
                    raise TimeoutError("Không kết nối được scrcpy qua adb forward")

                # Server mở video socket trước, rồi control socket (audio=false).
                self._video = connect()
                self._control = connect()
                self._connected.set()

                try:
                    name_bytes = self._recv_exact(self._video, 64)
                except ConnectionError as exc:
                    tail = " | ".join(self._server_log[-6:])
                    raise ConnectionError(
                        f"scrcpy socket đóng sớm. Server: {tail}"
                    ) from exc

                self.device_name = name_bytes.split(b"\x00", 1)[0].decode(
                    "utf-8", "ignore"
                )
                self._video.settimeout(None)
                self._control.settimeout(None)
                print(
                    f"[scrcpy] Kết nối: {self.device_name}, "
                    f"{self.width}x{self.height}"
                )
                self._start_decoder()
                return
            except (ConnectionError, RuntimeError, TimeoutError, OSError) as exc:
                last_error = exc
                print(f"[scrcpy] thử lại sau lỗi: {exc}")
                for sock in (self._video, self._control):
                    try:
                        sock.close() if sock else None
                    except Exception:
                        pass
                self._video = self._control = None
                self._connected.clear()
                self._kill_server()
                self.adb.remove_forward(LOCAL_FORWARD)
                time.sleep(0.5)

        raise RuntimeError(f"Không khởi động được scrcpy: {last_error}")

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
        ffmpeg = shutil.which("ffmpeg")
        if not ffmpeg:
            raise RuntimeError("Không tìm thấy ffmpeg; cài `apt install ffmpeg`")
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
            except (BrokenPipeError, OSError, ConnectionError, ValueError):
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
            except (ValueError, OSError, ConnectionError):
                pass  # ffmpeg bị đóng khi gọi close()
            except Exception as exc:  # pragma: no cover
                print(f"[scrcpy] decode dừng: {exc}")

        def drain_stderr() -> None:
            try:
                if self._ffmpeg and self._ffmpeg.stderr:
                    for line in self._ffmpeg.stderr:
                        text = line.rstrip()
                        if text:
                            self.ffmpeg_stderr.append(text)
                            if len(self.ffmpeg_stderr) > 200:
                                self.ffmpeg_stderr.pop(0)
            except (OSError, ValueError):
                pass

        for target in (pump, grab, drain_stderr):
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

    def _send(self, payload: bytes) -> bool:
        if not self._control:
            return False
        with self._control_lock:
            try:
                self._control.sendall(payload)
                return True
            except OSError as exc:
                print(f"[scrcpy] gửi lệnh lỗi: {exc}")
                return False

    @staticmethod
    def _touch_message(action: int, x: int, y: int, buttons: int) -> bytes:
        msg = bytearray(32)
        msg[0] = TYPE_INJECT_TOUCH_EVENT
        msg[1] = action
        msg[2:10] = POINTER_VIRTUAL_FINGER.to_bytes(8, "big")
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

    def tap(self, x: int, y: int, hold_ms: int = 70) -> bool:
        x = int(max(0, min(self.width - 1, x)))
        y = int(max(0, min(self.height - 1, y)))
        if not self._send(self._touch(ACTION_DOWN, x, y, buttons=0)):
            return False
        time.sleep(max(0.02, hold_ms / 1000.0))
        return self._send(self._touch(ACTION_UP, x, y, buttons=0))

    def swipe(
        self, x1: int, y1: int, x2: int, y2: int,
        duration_ms: int = 320, steps: int = 10,
    ) -> bool:
        ok = self._send(self._touch(ACTION_DOWN, int(x1), int(y1), buttons=0))
        for i in range(1, steps + 1):
            ratio = i / steps
            x = x1 + (x2 - x1) * ratio
            y = y1 + (y2 - y1) * ratio
            ok = self._send(self._touch(ACTION_MOVE, int(x), int(y), buttons=0)) and ok
            time.sleep(max(0.01, duration_ms / 1000.0 / steps))
        return self._send(self._touch(ACTION_UP, int(x2), int(y2), buttons=0)) and ok

    def back(self) -> bool:
        # scrcpy v5 đọc 1 byte action rồi inject KeyEvent với chính action đó.
        # Gửi mỗi ACTION_DOWN khiến phím BACK bị giữ (không có UP) → vô hiệu.
        if not self._send(bytes([TYPE_BACK_OR_SCREEN_ON, ACTION_DOWN])):
            return False
        time.sleep(0.05)
        return self._send(bytes([TYPE_BACK_OR_SCREEN_ON, ACTION_UP]))

    def close(self) -> None:
        self._stop.set()
        for sock in (self._video, self._control):
            try:
                sock.close() if sock else None
            except OSError:
                pass
        self._video = self._control = None
        if self._ffmpeg:
            try:
                if self._ffmpeg.stdin:
                    self._ffmpeg.stdin.close()
            except OSError:
                pass
            try:
                self._ffmpeg.wait(timeout=5)
            except Exception:
                try:
                    self._ffmpeg.kill()
                except Exception:
                    pass
            self._ffmpeg = None
        self._kill_server()
        self._connected.clear()
        self.adb.remove_forward(LOCAL_FORWARD)
