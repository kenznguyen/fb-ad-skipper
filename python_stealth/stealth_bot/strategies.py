"""Chiến lược bấm cho FlickJoy / game, tách hoàn toàn khỏi Accessibility."""

from __future__ import annotations

import random
import time
from dataclasses import dataclass, field
from typing import List, Optional

from .vision import Detection, Vision


@dataclass
class Action:
    kind: str          # "tap" | "swipe" | "restart"
    x: int = 0
    y: int = 0
    stealth_kind: str = "tap"
    reason: str = ""
    w: int = 0         # kích thước vùng nhận diện (để stealth co jitter)
    h: int = 0


class BaseStrategy:
    def __init__(self, vision: Vision, debug: bool = False):
        self.vision = vision
        self.debug = debug
        self.last_action_at: dict[str, float] = {}
        self.ad_context_until = 0.0

    def _ready(self, key: str, seconds: float) -> bool:
        return time.monotonic() - self.last_action_at.get(key, 0.0) >= seconds

    def _mark(self, key: str) -> None:
        self.last_action_at[key] = time.monotonic()

    def _say(self, message: str) -> None:
        if self.debug:
            print(f"[strategy] {message}")

    def decide(self, frame) -> Optional[Action]:  # pragma: no cover
        raise NotImplementedError

    def note_result(self, action: Action, success: bool) -> None:
        if not success:
            self.last_action_at[action.reason] = 0.0
            # Tap hỏng không được tính vào quota NHÂN ĐÔI của task.
            if isinstance(self, FlickJoyStrategy) and action.reason.startswith("double("):
                self.double_count = max(0, self.double_count - 1)
            self._say(f"thất bại: {action.reason}")


class FlickJoyStrategy(BaseStrategy):
    """Popup 'Đã tích lũy': NHÂN ĐÔI tối đa 3 lần/task, rồi Nhận ít hơn, reset."""

    MAX_DOUBLE = 3

    def __init__(self, vision: Vision, debug: bool = False):
        super().__init__(vision, debug)
        # Một task = một popup; đếm chung cho mọi biến thể template của nút
        # doubleCashBt ("NHÂN ĐÔI"/"NHẬN TẤT CẢ") và reset khi bấm "Nhận ít hơn".
        self.double_count = 0
        self.ad_started_at = 0.0

    def decide(self, frame) -> Optional[Action]:
        doubles = self.vision.match(frame, "double")
        less = self.vision.match(frame, "less")
        claims = self.vision.match(frame, "claim")
        closes = self.vision.match(frame, "close")
        closes += [d for d in self.vision.detect_close_heuristic(frame)
                   if time.monotonic() < self.ad_context_until]

        if not (doubles or less or claims or closes):
            if self.ad_started_at and time.monotonic() - self.ad_started_at > 120:
                self.ad_started_at = 0.0
                return Action(kind="restart", reason="ad_stuck")
            return None

        # QC đang mở: chờ nhịp 'ad' (policy áp dụng tối thiểu 35s cho QC thưởng).
        if closes:
            close = max(closes, key=lambda d: d.confidence)
            if self._ready("ad", 35.0):
                self._mark("ad")
                self.ad_context_until = time.monotonic() + 8.0
                self.ad_started_at = 0.0
                return Action(
                    "tap", close.x, close.y, "ad", f"close({close.confidence:.2f})",
                    close.w, close.h,
                )
            self.ad_started_at = self.ad_started_at or time.monotonic()
            return None

        # Popup nhân đôi.
        if doubles:
            double = max(doubles, key=lambda d: d.confidence)
            count = self.double_count
            if count < self.MAX_DOUBLE and self._ready("claim", 1.5):
                self._mark("claim")
                self.double_count = count + 1
                self.ad_context_until = time.monotonic() + 8.0
                self.ad_started_at = time.monotonic()
                return Action(
                    "tap", double.x, double.y, "claim",
                    f"double({count + 1}/{self.MAX_DOUBLE})", double.w, double.h,
                )
            # Đạt 3 lần → fallback "Nhận ít hơn".
            doubles = []

        if less:
            button = max(less, key=lambda d: d.confidence)
            if self._ready("claim", 1.5):
                self._mark("claim")
                self.double_count = 0
                self.ad_context_until = 0.0
                self.ad_started_at = 0.0
                return Action("tap", button.x, button.y, "claim", "less", button.w, button.h)

        if claims and self._ready("claim", 2.0):
            button = max(claims, key=lambda d: d.confidence)
            self._mark("claim")
            self.ad_context_until = time.monotonic() + 8.0
            self.ad_started_at = time.monotonic()
            return Action("tap", button.x, button.y, "claim", "claim", button.w, button.h)

        return None


class GameStrategy(BaseStrategy):
    """Game bấm banh: đóng QC → nhận thưởng → bấm banh màu."""

    def __init__(self, vision: Vision, debug: bool = False):
        super().__init__(vision, debug)
        self.last_ball_at = 0.0

    def decide(self, frame) -> Optional[Action]:
        closes = self.vision.match(frame, "close")
        claims = self.vision.match(frame, "claim") + self.vision.match(frame, "reward")
        closes += self.vision.detect_close_heuristic(frame)

        if closes and self._ready("ad", 35.0):
            close = max(closes, key=lambda d: d.confidence)
            self._mark("ad")
            return Action("tap", close.x, close.y, "ad", "close", close.w, close.h)

        if claims and self._ready("claim", 4.0):
            button = max(claims, key=lambda d: d.confidence)
            self._mark("claim")
            self.ad_context_until = time.monotonic() + 8.0
            return Action("tap", button.x, button.y, "claim", "reward", button.w, button.h)

        if time.monotonic() - self.last_ball_at >= 3.0:
            balls = self.vision.detect_balls(frame)
            if balls:
                x, y = random.choice(balls)
                self.last_ball_at = time.monotonic()
                return Action("tap", x, y, "tap", "ball")
        return None
