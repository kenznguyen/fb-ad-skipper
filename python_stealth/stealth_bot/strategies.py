"""Chiến lược bấm cho FlickJoy / game, tách hoàn toàn khỏi Accessibility."""

from __future__ import annotations

import random
import time
from dataclasses import dataclass
from typing import Optional

import numpy as np

from .vision import Detection, Vision


@dataclass
class Action:
    kind: str          # "tap" | "back" | "swipe" | "restart"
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
        self._last_say_at: dict[str, float] = {}
        self.ad_context_until = 0.0

    def _ready(self, key: str, seconds: float) -> bool:
        return time.monotonic() - self.last_action_at.get(key, 0.0) >= seconds

    def _mark(self, key: str) -> None:
        self.last_action_at[key] = time.monotonic()

    def _say(self, message: str) -> None:
        if self.debug:
            print(f"[strategy] {message}")

    def _say_once(self, key: str, message: str, interval: float = 10.0) -> None:
        """Log lý do từ chối nhiều frame liên tiếp chỉ 1 lần/interval."""
        now = time.monotonic()
        if now - self._last_say_at.get(key, 0.0) < interval:
            return
        self._last_say_at[key] = now
        self._say(message)

    def decide(self, frame, foreground: str = "") -> Optional[Action]:  # pragma: no cover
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

    def __init__(
        self,
        vision: Vision,
        debug: bool = False,
        claim_cooldown: float = 90.0,
        ad_context_window: float = 30.0,
        reward_wait: float = 25.0,
        no_fill_backoff: float = 30.0,
        no_fill_limit: int = 3,
        no_fill_long_backoff: float = 300.0,
        package: str = "com.popreels.dramas",
        reward_activity_keys: tuple[str, ...] = ("TaskGZActivity", "congratulation"),
        ad_web_keys: tuple[str, ...] = (
            "TTFullWebActivity", "Pangle", "bytedance", "OceanEngine",
        ),
        passive_ad_activity_keys: tuple[str, ...] = (),
    ):
        super().__init__(vision, debug)
        # Một task = một popup; đếm chung cho mọi biến thể template của nút
        # doubleCashBt ("NHÂN ĐÔI"/"NHẬN TẤT CẢ") và reset khi bấm "Nhận ít hơn".
        self.double_count = 0
        self.ad_started_at = 0.0
        # APK dùng AppLovin MAX; luồng Bigo mất ~15s mới có ad. Các khoảng
        # thời gian này nằm ở strategy (app-specific), không đưa vào stealth.
        self.claim_cooldown = claim_cooldown
        self.ad_context_window = ad_context_window
        self.reward_wait = reward_wait
        self.no_fill_backoff = no_fill_backoff
        # Nếu backend liên tục no-fill, bấm tiếp chỉ tạo thêm request bị
        # throttle ("Ad requests are too frequent"). Sau vài lần liên tiếp
        # thì nghỉ dài thay vì lặp chu trình claim → backoff → claim.
        self.no_fill_limit = max(1, no_fill_limit)
        self.no_fill_long_backoff = no_fill_long_backoff
        self.no_fill_streak = 0
        self.pending_reward_at = 0.0
        self.no_fill_until = 0.0
        # App-specific gate: strategy không tự bấm khi focus đang ở app khác.
        self.package = package
        self.reward_activity_keys = reward_activity_keys
        self.ad_web_keys = ad_web_keys
        # QC fullscreen không có nút close ngay lúc vào (AppLovin chỉ hiện close
        # sau skip → CH Play → back). Không tính no-fill trong lúc ad chạy, và
        # coi việc quay lại màn hình app là QC đã kết thúc.
        self.passive_ad_activity_keys = passive_ad_activity_keys
        self._in_passive_ad = False
        # StoryBlast bật auto-chain thì tự bấm claim theo state machine; không
        # để base strategy bấm lại lần nữa dù có template claim trong thư mục.
        self.claim_enabled = True

    def _reset_pending(self) -> None:
        self.pending_reward_at = 0.0
        self.no_fill_until = 0.0
        self.no_fill_streak = 0
        self.ad_context_until = 0.0
        self.ad_started_at = 0.0

    def _note_no_fill(self, now: float) -> None:
        """QC không hiện sau khi bấm nhận: backoff, rồi nghỉ dài nếu lặp."""
        self.pending_reward_at = 0.0
        # Nếu giữ ad_started_at, ngay frame sau base sẽ trả restart('ad_stuck')
        # dù app đang chạy bình thường sau no-fill.
        self.ad_started_at = 0.0
        self.no_fill_streak += 1
        if self.no_fill_streak >= self.no_fill_limit:
            self.no_fill_until = max(
                self.no_fill_until, now + self.no_fill_long_backoff
            )
            self._say(
                f"QC không tải sau {self.reward_wait:.0f}s → "
                f"{self.no_fill_streak}/{self.no_fill_limit} lần liên tiếp, "
                f"nghỉ dài {self.no_fill_long_backoff:.0f}s"
            )
            self.no_fill_streak = 0
            return
        self.no_fill_until = max(self.no_fill_until, now + self.no_fill_backoff)
        self._say(
            f"QC không tải sau {self.reward_wait:.0f}s → "
            f"tạm dừng nhận thưởng {self.no_fill_backoff:.0f}s "
            f"({self.no_fill_streak}/{self.no_fill_limit})"
        )

    def decide(self, frame, foreground: str = "") -> Optional[Action]:
        now = time.monotonic()
        in_passive_ad = bool(foreground) and any(
            key in foreground for key in self.passive_ad_activity_keys
        )
        if in_passive_ad and not self._in_passive_ad:
            self._say("quảng cáo fullscreen → chờ QC kết thúc")
        if not in_passive_ad and self._in_passive_ad:
            # AppLovin cần skip → CH Play → back → close; không có nút close
            # ngay lúc vào. Coi việc quay lại app là QC kết thúc, không no-fill.
            self.pending_reward_at = 0.0
            self.no_fill_until = 0.0
            self.ad_context_until = 0.0
            self.ad_started_at = 0.0
        self._in_passive_ad = in_passive_ad

        # Bấm nhận thưởng mà QC không hiện trong reward_wait → SDK đang no-fill.
        # Không áp dụng khi QC đang chạy (không có nút close để detect).
        if (
            self.pending_reward_at
            and not in_passive_ad
            and now - self.pending_reward_at >= self.reward_wait
        ):
            self._note_no_fill(now)

        # Chỉ tác động khi FlickJoy (hoặc web ad của nó) đang có focus. Không
        # bao giờ bấm vào màn hình ai.antigem dù vision có nhận nhầm template.
        if foreground:
            is_ad_web = any(key in foreground for key in self.ad_web_keys)
            is_target = self.package in foreground or is_ad_web
            if not is_target:
                # Không tin vision khi focus đang ở app khác: scrcpy có thể
                # giữ frame cũ của popup trong lúc chuyển màn hình.
                head = foreground.splitlines()[0] if foreground else ""
                self._say(f"bỏ qua frame, focus={head[:60]}")
                return None
            if is_ad_web:
                if self._ready("ad", 35.0):
                    self._mark("ad")
                    self._reset_pending()
                    self._say("web ad fullscreen → back()")
                    return Action("back", reason="web_ad", stealth_kind="ad")
                return None
            # FlickJoy chỉ nhận thưởng trên popup chúc mừng. Với app không có
            # activity popup riêng (StoryBlast), để trống tuple → mọi màn hình
            # của package đều được phép nhận thưởng.
            on_reward = (
                not self.reward_activity_keys
                or any(key in foreground for key in self.reward_activity_keys)
            )
        else:
            on_reward = True

        if in_passive_ad:
            return None

        doubles = self.vision.match(frame, "double") if on_reward else []
        less = self.vision.match(frame, "less") if on_reward else []
        claims = self.vision.match(frame, "claim") if on_reward and self.claim_enabled else []
        closes = self.vision.match(frame, "close")
        closes += [
            d for d in self.vision.detect_close_heuristic(frame)
            if now < self.ad_context_until
        ]

        if not (doubles or less or claims or closes):
            if self.ad_started_at and now - self.ad_started_at > 120:
                self.ad_started_at = 0.0
                return Action(kind="restart", reason="ad_stuck")
            return None

        # QC đang mở: chờ nhịp 'ad' (stealth áp dụng tối thiểu 35s cho QC thưởng).
        if closes:
            close = max(closes, key=lambda d: d.confidence)
            if self._ready("ad", 35.0):
                self._mark("ad")
                self._reset_pending()
                self.ad_context_until = now + self.ad_context_window
                return Action(
                    "tap", close.x, close.y, "ad", f"close({close.confidence:.2f})",
                    close.w, close.h,
                )
            self.ad_started_at = self.ad_started_at or now
            return None

        if now < self.no_fill_until:
            return None

        # Popup nhân đôi.
        if doubles:
            double = max(doubles, key=lambda d: d.confidence)
            count = self.double_count
            if count < self.MAX_DOUBLE and self._ready("claim", self.claim_cooldown):
                self._mark("claim")
                self.double_count = count + 1
                self.pending_reward_at = now
                self.ad_context_until = now + self.ad_context_window
                self.ad_started_at = now
                return Action(
                    "tap", double.x, double.y, "claim",
                    f"double({count + 1}/{self.MAX_DOUBLE})", double.w, double.h,
                )
            # Đạt 3 lần → fallback "Nhận ít hơn".
            doubles = []

        if less:
            button = max(less, key=lambda d: d.confidence)
            # Đang chờ QC sau NHÂN ĐÔI: tuyệt đối không bấm "Nhận ít hơn"
            # (nút này cũng có thể trigger request quảng cáo, bấm thêm chỉ làm
            # spam request và giữ popup lại).
            if self.pending_reward_at:
                return None
            # Mỗi task chỉ bấm "Nhận ít hơn" 1 lần; nếu popup vẫn đứng yên
            # nghĩa là QC no-fill → nghỉ dài thay vì bấm lặp.
            if self._ready("less", self.no_fill_backoff):
                self._mark("less")
                self.double_count = 0
                self.no_fill_streak = 0
                self.pending_reward_at = 0.0
                self.no_fill_until = now + self.no_fill_backoff
                self.ad_context_until = 0.0
                self.ad_started_at = 0.0
                return Action("tap", button.x, button.y, "claim", "less", button.w, button.h)

        if claims and self._ready("claim", self.claim_cooldown):
            button = max(claims, key=lambda d: d.confidence)
            self._mark("claim")
            self.pending_reward_at = now
            self.ad_context_until = now + self.ad_context_window
            self.ad_started_at = now
            return Action("tap", button.x, button.y, "claim", "claim", button.w, button.h)

        return None


class StoryBlastStrategy(FlickJoyStrategy):
    """StoryBlast (`com.story.blast.video.play`): dùng chung nhịp QC/no-fill.

    Khác FlickJoy: không ép activity popup cụ thể. Auto-chain bấm Piggy Bank →
    Nhận thưởng bằng màu tại tọa độ neo; base strategy vẫn xử lý template
    `double`/`less`/`close` nếu có trong templates/storyblast/.
    """

    PACKAGE = "com.story.blast.video.play"
    # Manifest khai báo MAX mediation với nhiều mạng; quảng cáo thưởng có thể
    # do bất kỳ activity nào dưới đây phục vụ (đã quan sát AppLovin + Mintegral).
    PASSIVE_AD_ACTIVITIES = (
        "AppLovinFullscreenActivity",
        "AppLovinFullscreenImmersiveActivity",
        "MBRewardVideoActivity",
        "TTRewardVideoActivity",
        "TTRewardExpressVideoActivity",
        "ATRewardVideoActivity",
        "VungleActivity",
        "InneractiveFullscreenAdActivity",
        "InMobiAdActivity",
        "sg.bigo.ads.api.AdActivity",
    )
    AD_WEB_ACTIVITIES = (
        "TTLandingPageActivity",
        "TTPlayableLandingPageActivity",
        "TTWebsiteActivity",
        "WebLandPageActivity",
        "AppLovinWebViewActivity",
        "sg.bigo.ads.controller.form.AdFormActivity",
    )
    # Ngưỡng no-fill: bấm claim mà không thấy activity QC trong 120s. Đây KHÔNG
    # phải timeout playable — AppLovin không tự đóng và cần skip thủ công.
    REWARD_WAIT = 120.0
    STORE_ACTIVITIES = ("com.android.vending", "com.google.android.finsky")
    # Skip hiện ở góc trái trên khi playable sang trang 2/2 và hết countdown.
    # Tỷ lệ tính theo frame scrcpy (480x1066), tương đương ~(81,180)/1080x2400.
    SKIP_X_RATIO = 0.075
    SKIP_Y_RATIO = 0.075
    # Chỉ AppLovin có luồng skip → CH Play → back → close đã validate được.
    # Mintegral playable có m-playable-close nhưng clickable=false và tap
    # không có tác dụng, nên các mạng khác chỉ chờ QC tự đóng.
    APPLOVIN_SKIP_KEYS = (
        "AppLovinFullscreenActivity",
        "AppLovinFullscreenImmersiveActivity",
    )
    SKIP_AFTER = 75.0  # thời điểm dự kiến hết countdown trang 2/2

    # Auto-chain trên tab Clip nhanh: tọa độ device 1080x2400 đã validate.
    # Dùng tỷ lệ cố định này + màu tại điểm neo (không dùng template NCC vì
    # vùng crop là màu phẳng, NCC cho confidence 1.0 ở cả vùng đen).
    PIGGY_X_RATIO = 970 / 1080
    PIGGY_Y_RATIO = 547 / 2400
    CLAIM_X_RATIO = 583 / 1080
    CLAIM_Y_RATIO = 1503 / 2400
    # Màu BGR tại 2 điểm neo, lấy từ frame scrcpy đã validate.
    # Icon Piggy Bank ở tab Khám phá nằm thấp hơn ~84px device, nên màu tại
    # (970,547) không khớp → chặn auto-chain khi đang ở tab khác.
    PIGGY_ANCHOR_BGR = (58, 141, 193)    # RGB(193,141,58)
    CLAIM_ANCHOR_BGR = (188, 165, 140)   # RGB(140,165,188)
    ANCHOR_TOL = 40
    ANCHOR_COVERAGE = 0.30
    ANCHOR_W_RATIO = 0.02
    ANCHOR_H_RATIO = 0.012
    CHAIN_STAGE_TIMEOUT = 15.0

    def __init__(self, vision: Vision, debug: bool = False, **kwargs):
        kwargs.setdefault("package", self.PACKAGE)
        kwargs.setdefault("reward_activity_keys", ())
        kwargs.setdefault("passive_ad_activity_keys", self.PASSIVE_AD_ACTIVITIES)
        kwargs.setdefault("ad_web_keys", self.AD_WEB_ACTIVITIES)
        kwargs.setdefault("reward_wait", self.REWARD_WAIT)
        self.store_activity_keys = kwargs.pop(
            "store_activity_keys", self.STORE_ACTIVITIES
        )
        self.skip_after = kwargs.pop("skip_after", self.SKIP_AFTER)
        self.skip_x_ratio = kwargs.pop("skip_x_ratio", self.SKIP_X_RATIO)
        self.skip_y_ratio = kwargs.pop("skip_y_ratio", self.SKIP_Y_RATIO)
        self.store_back_delay = kwargs.pop("store_back_delay", 5.0)
        self.skip_retry_interval = kwargs.pop("skip_retry_interval", 10.0)
        self.max_skip_retries = kwargs.pop("max_skip_retries", 3)
        self.auto_chain = kwargs.pop("auto_chain", True)
        self.chain_delay = kwargs.pop("chain_delay", 3.0)
        self.chain_cooldown = kwargs.pop("chain_cooldown", 90.0)
        self.chain_stage_timeout = kwargs.pop(
            "chain_stage_timeout", self.CHAIN_STAGE_TIMEOUT
        )
        super().__init__(vision, debug, **kwargs)
        self.claim_enabled = not self.auto_chain
        self._passive_started_at = 0.0
        self._skip_retries = 0
        self._store_seen = False
        self._store_at = 0.0
        self._chain_stage = 0          # 0 = chờ Piggy Bank, 1 = chờ Nhận thưởng
        self._chain_at = 0.0
        self._chain_until = 0.0

    def _anchor_ok(
        self, frame, color: tuple[int, int, int], x_ratio: float, y_ratio: float
    ) -> bool:
        """Kiểm tra màu tại điểm neo; không cần template hay Accessibility.

        frame=None (self-test) thì coi như hợp lệ. Ảnh scrcpy là BGR.
        """
        if frame is None:
            return True
        h, w = frame.shape[:2]
        cx, cy = int(w * x_ratio), int(h * y_ratio)
        rw = max(6, int(w * self.ANCHOR_W_RATIO))
        rh = max(6, int(h * self.ANCHOR_H_RATIO))
        region = frame[
            max(0, cy - rh):min(h, cy + rh),
            max(0, cx - rw):min(w, cx + rw),
        ].astype(np.int16)
        if region.size == 0:
            return False
        diff = np.abs(region - np.asarray(color, dtype=np.int16)).max(axis=2)
        hits = float(np.count_nonzero(diff <= self.ANCHOR_TOL))
        return hits / diff.size >= self.ANCHOR_COVERAGE

    def _auto_chain(self, frame, foreground: str, now: float) -> Optional[Action]:
        """Tab Clip nhanh → Piggy Bank → popup 'Phần thưởng!' → Nhận thưởng.

        Chỉ chạm Screen khi package StoryBlast có focus VÀ màu tại điểm neo
        khớp. Tọa độ device 1080x2400 được scale sang frame scrcpy. Không dùng
        Accessibility Service.
        """
        if not self.auto_chain:
            return None
        if not foreground or self.package not in foreground:
            self._chain_stage = 0
            return None
        if any(key in foreground for key in self.ad_web_keys):
            return None
        if now < self.no_fill_until or now < self._chain_until:
            return None

        h, w = frame.shape[:2] if frame is not None else (1066, 480)

        if self._chain_stage == 1:
            if now - self._chain_at > self.chain_stage_timeout:
                # Popup không xuất hiện: về stage 0, không bấm claim bừa.
                self._chain_stage = 0
            else:
                if now - self._chain_at < self.chain_delay:
                    return None
                if not self._anchor_ok(
                    frame, self.CLAIM_ANCHOR_BGR,
                    self.CLAIM_X_RATIO, self.CLAIM_Y_RATIO,
                ):
                    self._say_once(
                        "claim_wrong_anchor",
                        "bỏ qua claim auto: popup 'Phần thưởng!' sai vị trí",
                    )
                    return None
                x, y = int(w * self.CLAIM_X_RATIO), int(h * self.CLAIM_Y_RATIO)
                self._chain_stage = 0
                self._mark("claim")
                self.pending_reward_at = now
                # QC StoryBlast là fullscreen passive: không có nút close trên feed.
                # Không mở ad_context_until ở đây, nếu không heuristic X sẽ bắn nhầm.
                self.ad_started_at = now
                self._chain_until = now + self.chain_cooldown
                self._say("Clip nhanh → Nhận thưởng (auto)")
                return Action("tap", x, y, "claim", "claim", 200, 50)

        if not self._anchor_ok(
            frame, self.PIGGY_ANCHOR_BGR, self.PIGGY_X_RATIO, self.PIGGY_Y_RATIO
        ):
            self._say_once(
                "piggy_wrong_anchor",
                "bỏ qua auto-chain: Piggy Bank sai vị trí (không phải tab Clip nhanh)",
            )
            return None
        x, y = int(w * self.PIGGY_X_RATIO), int(h * self.PIGGY_Y_RATIO)
        self._chain_stage = 1
        self._chain_at = now
        self._say("Clip nhanh → Piggy Bank (auto)")
        return Action("tap", x, y, "claim", "piggy", 100, 100)

    def decide(self, frame, foreground: str = "") -> Optional[Action]:
        now = time.monotonic()
        in_ad = bool(foreground) and any(
            key in foreground for key in self.passive_ad_activity_keys
        )
        in_store = bool(foreground) and any(
            key in foreground for key in self.store_activity_keys
        )

        # Skip góc trái đẩy sang CH Play. Không bấm gì trên store; chỉ back()
        # sau khi trang store kịp mở để quay lại đúng trang quảng cáo.
        if in_store:
            if not self._store_seen:
                self._store_seen = True
                self._store_at = now
                self._say("skip → CH Play → chờ back()")
            if now - self._store_at >= self.store_back_delay and self._ready(
                "flow", 3.0
            ):
                # Chỉ mark "flow" để chính back() này không tự chặn lần sau.
                # Đừng mark "ad": stealth_kind="flow" đã tách nhịp khỏi 35s của close.
                self._mark("flow")
                return Action("back", reason="store_back", stealth_kind="flow")
            return None

        if in_ad:
            # Giữ base strategy đồng bộ trạng thái QC/no-fill trong lúc ad chạy.
            super().decide(frame, foreground)
            self._chain_stage = 0

            if self._store_seen:
                # Về lại trang quảng cáo: lúc này nút đóng mới hiện ra.
                # Không mở ad_context_until ở đây: heuristic X chỉ được phép
                # dùng trong nhánh này, không được mang sang feed sau khi đóng.
                closes = list(self.vision.match(frame, "close"))
                if frame is not None:
                    closes += self.vision.detect_close_heuristic(frame)
                if closes and self._ready("ad", 3.0):
                    close = max(closes, key=lambda d: d.confidence)
                    self._mark("ad")
                    self._store_seen = False
                    self._skip_retries = self.max_skip_retries
                    return Action(
                        "tap", close.x, close.y, "ad", "close_after_store",
                        close.w, close.h,
                    )
                return None

            if not self._passive_started_at:
                self._passive_started_at = now
                self._skip_retries = 0

            is_applovin = any(key in foreground for key in self.APPLOVIN_SKIP_KEYS)
            if (
                is_applovin
                and now - self._passive_started_at >= self.skip_after
                and self._skip_retries < self.max_skip_retries
                and self._ready("passive_skip", self.skip_retry_interval)
            ):
                self._mark("passive_skip")
                self._skip_retries += 1
                h, w = frame.shape[:2] if frame is not None else (1066, 480)
                x, y = int(w * self.skip_x_ratio), int(h * self.skip_y_ratio)
                self._say(f"AppLovin → skip góc trái ({x},{y})")
                return Action(
                    "tap", x, y, "flow", "passive_skip", 40, 40
                )
            return None

        # Rời khỏi quảng cáo về app: reward đã được cộng, reset no-fill.
        # Đóng hẳn cửa sổ heuristic X để không bắn nhầm trên feed.
        if self._store_seen:
            self._store_seen = False
        self.ad_context_until = 0.0
        self._passive_started_at = 0.0
        self._skip_retries = 0
        base_action = super().decide(frame, foreground)
        # Base có thể vừa mở ad_context khi thấy close; trên feed StoryBlast đó
        # là nhận nhầm. Đóng lại dù base có action hay không (auto-chain không
        # bao giờ được kế thừa cửa sổ heuristic của QC).
        self.ad_context_until = 0.0
        # Auto-chain chỉ chạy khi base không có action ưu tiên (close/no-fill).
        return base_action or self._auto_chain(frame, foreground, now)


class GameStrategy(BaseStrategy):
    """Game bấm banh: đóng QC → nhận thưởng → bấm banh màu."""

    def __init__(self, vision: Vision, debug: bool = False):
        super().__init__(vision, debug)
        self.last_ball_at = 0.0

    def decide(self, frame, foreground: str = "") -> Optional[Action]:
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
