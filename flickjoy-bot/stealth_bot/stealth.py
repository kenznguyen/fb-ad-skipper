"""Stealth policy độc lập: nhịp người, jitter, session, backoff.

Không biết app đang hiển thị gì; chỉ nhận lệnh "chuẩn bị hành động" và trả
thời gian/chuột có vẻ người. Vision/strategy ở module khác.
"""

from __future__ import annotations

import random
import time
from dataclasses import dataclass, field
from typing import Dict


@dataclass
class StealthConfig:
    tap_min_ms: int = 140
    tap_max_ms: int = 380
    # Thời lượng hold nút (ms) ngẫu nhiên — tránh nhịp đều tăm khi bấm.
    tap_hold_min_ms: int = 40
    tap_hold_max_ms: int = 120
    claim_min_ms: int = 1_800
    claim_max_ms: int = 4_500
    # QC thưởng: tối thiểu 35s như bản game (tránh vòng lặp nhận thưởng).
    ad_wait_min_ms: int = 35_000
    ad_wait_max_ms: int = 55_000
    # Điều hướng trong QC (skip → store → back → close): không áp nhịp 35s,
    # nếu không chuỗi bị kéo thêm ~70–110s và lỡ cửa sổ nút đóng.
    flow_min_ms: int = 300
    flow_max_ms: int = 800
    jitter_px: int = 8
    idle_probability: float = 0.06
    idle_min_ms: int = 700
    idle_max_ms: int = 2_400
    max_actions_session: int = 120
    session_rest_ms: int = 15_000
    backoff_after_fail_ms: int = 4_000
    debug: bool = False


@dataclass
class StealthPolicy:
    config: StealthConfig = field(default_factory=StealthConfig)
    screen: tuple[int, int] = (1080, 2400)

    last_action_at: Dict[str, float] = field(default_factory=dict)
    action_count: int = 0
    last_note_success: bool = True

    def jitter(self, x: float, y: float, w: int = 0, h: int = 0) -> tuple[int, int]:
        # Nút đông nhỏ (X quảng cáo ~15px ở frame 480x1066) không chịu được
        # jitter ±8px; co jitter theo kích thước thật của vùng nhận diện.
        radius = self.config.jitter_px
        if w > 0 and h > 0:
            radius = max(1, min(radius, min(w, h) // 4))
        jx = int(x + random.uniform(-radius, radius))
        jy = int(y + random.uniform(-radius, radius))
        return (
            max(2, min(self.screen[0] - 3, jx)),
            max(2, min(self.screen[1] - 3, jy)),
        )

    def _range_for(self, kind: str) -> tuple[int, int]:
        if kind == "ad":
            return self.config.ad_wait_min_ms, self.config.ad_wait_max_ms
        if kind == "flow":
            return self.config.flow_min_ms, self.config.flow_max_ms
        if kind == "claim":
            return self.config.claim_min_ms, self.config.claim_max_ms
        return self.config.tap_min_ms, self.config.tap_max_ms

    def wait_for(self, kind: str = "tap") -> None:
        """Chờ cho tới khi nhịp của loại hành động này hợp lệ."""
        low, high = self._range_for(kind)
        desired = random.uniform(low / 1000.0, high / 1000.0)
        last = self.last_action_at.get(kind, 0.0)
        remaining = desired - (time.monotonic() - last)
        if remaining > 0:
            time.sleep(remaining)

        # Thỉnh thoảng "do dự" kiểu người.
        if random.random() < self.config.idle_probability:
            time.sleep(random.uniform(self.config.idle_min_ms, self.config.idle_max_ms) / 1000.0)

        # Nghỉ ngắn sau một chuỗi hành động dài.
        if self.action_count >= self.config.max_actions_session:
            time.sleep(self.config.session_rest_ms / 1000.0)
            self.action_count = 0

        if not self.last_note_success:
            time.sleep(self.config.backoff_after_fail_ms / 1000.0)
            self.last_note_success = True

    def hold_duration(self) -> float:
        """Thời lượng hold nút (s) ngẫu nhiên theo stealth policy."""
        return random.uniform(
            self.config.tap_hold_min_ms, self.config.tap_hold_max_ms
        ) / 1000.0

    def note(self, kind: str = "tap", success: bool = True) -> None:
        self.last_action_at[kind] = time.monotonic()
        self.last_note_success = success
        if success:
            self.action_count += 1
        if self.config.debug:
            print(f"[stealth] {kind} success={success} count={self.action_count}")
