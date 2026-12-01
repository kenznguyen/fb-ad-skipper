"""Chiến lược bấm cho FlickJoy / StoryBlast, tách hoàn toàn khỏi Accessibility."""

from __future__ import annotations

import random
import time
from dataclasses import dataclass
from typing import Optional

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


@dataclass(frozen=True)
class AdNetworkProfile:
    """Runtime profile cho từng nhà cung cấp QC.

    Policy stealth vẫn không biết provider; riêng strategy target dùng profile
    này để chọn cơ chế khác nhau (AppLovin/Mintegral/Pangle/Bigo...).
    """
    name: str
    activity_keys: tuple[str, ...] = ()
    pre_reward_store_flow: bool = False
    double_close_after_cta: bool = False
    cta_fallback_box: Optional[tuple[int, int, int, int]] = None
    max_close_attempts: int = 3
    max_playable_cta_taps: int = 0


UNKNOWN_NETWORK = AdNetworkProfile("unknown")
APPLOVIN_PROFILE = AdNetworkProfile(
    "applovin",
    activity_keys=("AppLovinFullscreenActivity", "AppLovinFullscreenImmersiveActivity"),
    pre_reward_store_flow=True,
    max_close_attempts=3,
)
MINTEGRAL_PROFILE = AdNetworkProfile(
    "mintegral",
    activity_keys=("MBRewardVideoActivity", "mbridge", "Mintegral"),
    double_close_after_cta=True,
    cta_fallback_box=(540, 1200, 400, 300),
    max_close_attempts=3,
    max_playable_cta_taps=1,
)
PANGLE_PROFILE = AdNetworkProfile(
    "pangle",
    activity_keys=("TTFullWebActivity", "TTReward", "bytedance", "Pangle"),
    max_close_attempts=3,
)
BIGO_PROFILE = AdNetworkProfile(
    "bigo",
    activity_keys=("sg.bigo.ads", "Bigo"),
    max_close_attempts=3,
)
AD_NETWORKS = (APPLOVIN_PROFILE, MINTEGRAL_PROFILE, PANGLE_PROFILE, BIGO_PROFILE)

# Activity fullscreen của SDK quảng cáo. Quan sát trên máy thật (Redmi
# M2012K10C): FlickJoy phục vụ QC thưởng bằng AppLovin, StoryBlast bằng
# Mintegral; cùng một APK có thể nhận thêm mạng khác qua MAX mediation.
# Đang ở các activity này nghĩa là QC đang chạy: không bấm claim và không
# được tính reward_wait là no-fill.
PASSIVE_AD_ACTIVITIES = (
    "AppLovinFullscreenActivity",
    "AppLovinFullscreenImmersiveActivity",
    "MBRewardVideoActivity",
    "TTRewardVideoActivity",
    "TTRewardExpressVideoActivity",
    "TTFullScreenExpressVideoActivity",
    "ATRewardVideoActivity",
    "VungleActivity",
    "InneractiveFullscreenAdActivity",
    "InMobiAdActivity",
    "sg.bigo.ads.api.AdActivity",
    "com.google.android.gms.ads.AdActivity",
    "moloco",
)


def classify_ad_network(foreground: str) -> AdNetworkProfile:
    """Map foreground activity → profile. Không đưa thông tin này vào stealth."""
    fg = (foreground or "").lower()
    for profile in AD_NETWORKS:
        if any(key.lower() in fg for key in profile.activity_keys):
            return profile
    return UNKNOWN_NETWORK


class BaseStrategy:
    # Mặc định đứng im khi QC fullscreen đang chạy; FlickJoy override = False
    # để vẫn bấm nút đóng bằng template/heuristic.
    IDLE_DURING_PASSIVE_AD = True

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
            # `_mark` dùng kind stealth; `note_result` trước đây reset nhầm
            # action.reason khiến cooldown claim/ad/flow không được hoàn trả.
            self.last_action_at[action.stealth_kind] = 0.0
            self.last_action_at[action.reason] = 0.0
            # Tap hỏng không được tính vào quota NHÂN ĐÔI của task.
            if isinstance(self, FlickJoyStrategy) and action.reason.startswith("double("):
                self.double_count = max(0, self.double_count - 1)
            if isinstance(self, StoryBlastStrategy) and action.reason == "skip_after_reward":
                self._reward_skip_retries = max(0, self._reward_skip_retries - 1)
            if isinstance(self, StoryBlastStrategy) and action.reason == "close_after_store":
                self._store_close_retries = max(0, self._store_close_retries - 1)
            if isinstance(self, StoryBlastStrategy) and action.reason == "playable_cta":
                self._cta_retries = max(0, self._cta_retries - 1)
            if isinstance(self, StoryBlastStrategy) and action.reason in ("speed_settings", "speed_3x"):
                self._speed_at = 0.0
            if isinstance(self, StoryBlastStrategy) and action.reason == "gift_claim":
                # Tap Nhận thưởng trượt nhưng popup vẫn mở: mở lại ngay thay
                # vì bị _chain_until khoá 90s và bị tính no-fill oan.
                self._chain_until = 0.0
                self._chain_stage = 1
                self._chain_at = time.monotonic()
                self._chain_due = self._chain_at
                self.pending_reward_at = 0.0
                self.ad_started_at = 0.0
            self._say(f"thất bại: {action.reason}")
        if action.kind == "restart" and isinstance(self, FlickJoyStrategy):
            self._reset_pending()
            self.no_fill_streak = 0


class FlickJoyStrategy(BaseStrategy):
    """Popup 'Đã tích lũy': NHÂN ĐÔI tối đa 3 lần/task, rồi Nhận ít hơn, reset."""

    MAX_DOUBLE = 3
    # FlickJoy đóng QC bằng template/heuristic (không có UI dump như
    # StoryBlast), nên vẫn chạy nhánh close trong lúc ad foreground; chỉ
    # không tính reward_wait là no-fill.
    IDLE_DURING_PASSIVE_AD = False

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
            "TTFullWebActivity", "TTLandingPageActivity",
            "TTPlayableLandingPageActivity", "TTWebsiteActivity",
            "TTAppOpenAdActivity", "OceanEngine",
            "InMobiAdActivity",
            "com.google.android.gms.ads.AdActivity",
            "moloco", "FullscreenWebviewActivity",
        ),
        passive_ad_activity_keys: tuple[str, ...] = PASSIVE_AD_ACTIVITIES,
        store_activity_keys: tuple[str, ...] = (
            "com.xiaomi.market", "com.android.vending", "com.google.android.finsky",
        ),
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
        self.store_activity_keys = store_activity_keys
        self._in_store = False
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

    def _close_ad(self, frame, now: float):
        """Xử lý nút đóng QC: template close + heuristic X, nhịp 'ad' 35s.

        Cùng logic cho FlickJoy và StoryBlast; giữ một chỗ duy nhất để quy tắc
        đóng quảng cáo không bị phân ngả giữa hai strategy.
        """
        closes = self.vision.match(frame, "close")
        if now < self.ad_context_until:
            closes += self.vision.detect_close_heuristic(frame)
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
        return None
        self.no_fill_until = max(self.no_fill_until, now + self.no_fill_backoff)
        self._say(
            f"QC không tải sau {self.reward_wait:.0f}s → "
            f"tạm dừng nhận thưởng {self.no_fill_backoff:.0f}s "
            f"({self.no_fill_streak}/{self.no_fill_limit})"
        )

    def decide(self, frame, foreground: str = "") -> Optional[Action]:
        now = time.monotonic()
        fg = foreground.lower()
        in_passive_ad = bool(fg) and any(
            key.lower() in fg for key in self.passive_ad_activity_keys
        )
        in_store = bool(fg) and any(
            key.lower() in fg for key in self.store_activity_keys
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

        if in_store and not self._in_store:
            self._say("CH Play/store mở → back()")
        if not in_store and self._in_store:
            self.pending_reward_at = 0.0
            self.no_fill_until = 0.0
            self.ad_context_until = 0.0
            self.ad_started_at = 0.0
        self._in_store = in_store

        # Bấm nhận thưởng mà QC không hiện trong reward_wait → SDK đang no-fill.
        # Không áp dụng khi QC đang chạy (không có nút close để detect).
        if (
            self.pending_reward_at
            and not in_passive_ad
            and not in_store
            and now - self.pending_reward_at >= self.reward_wait
        ):
            self._note_no_fill(now)

        if in_store:
            if self._ready("flow", 3.0):
                self._mark("flow")
                return Action("back", reason="store_back", stealth_kind="flow")
            return None

        # Chỉ tác động khi FlickJoy (hoặc web ad của nó) đang có focus. Không
        # bao giờ bấm vào màn hình ai.antigem dù vision có nhận nhầm template.
        if foreground:
            is_ad_web = any(key.lower() in fg for key in self.ad_web_keys)
            is_target = self.package.lower() in fg or is_ad_web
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
                or any(key.lower() in fg for key in self.reward_activity_keys)
            )
        else:
            # dumpsys lỗi hoặc chưa có mCurrentFocus: không coi là "đang ở popup
            # thưởng" rồi bấm theo template khi không biết app nào đang hiện.
            self._say_once("no_foreground", "bỏ qua frame, không đọc được focus")
            return None

        if in_passive_ad:
            if self.IDLE_DURING_PASSIVE_AD:
                return None
            # Giữ heuristic X sống trong suốt QC: nút đóng AppLovin thường chỉ
            # hiện sau khi hết video (>30s kể từ lúc bấm claim).
            self.ad_context_until = max(self.ad_context_until, now + 5.0)
            if not self.ad_started_at:
                self.ad_started_at = now
            if now - self.ad_started_at > 120:
                self.ad_started_at = 0.0
                return Action(kind="restart", reason="ad_stuck")

        result = self._close_ad(frame, now)
        if result is not None:
            return result

        if now < self.no_fill_until:
            return None

        doubles = self.vision.match(frame, "double") if on_reward else []
        # Chỉ match "Nhận ít hơn" khi không có nút NHÂN ĐÔI sẽ bấm ngay.
        will_double = (
            bool(doubles)
            and self.double_count < self.MAX_DOUBLE
            and self._ready("claim", self.claim_cooldown)
        )
        less = self.vision.match(frame, "less") if on_reward and not will_double else []
        claims = self.vision.match(frame, "claim") if on_reward and self.claim_enabled else []

        if not (doubles or less or claims):
            if self.ad_started_at and now - self.ad_started_at > 120:
                self.ad_started_at = 0.0
                return Action(kind="restart", reason="ad_stuck")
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

    Khác FlickJoy: không ép activity popup cụ thể. Auto-chain chỉ bấm nút
    'Nhận thưởng' của popup Hộp quà 'Phần thưởng!' (do CLI báo qua UI dump);
    base strategy vẫn xử lý template `double`/`less`/`close` nếu có.
    """

    PACKAGE = "com.story.blast.video.play"
    # StoryBlast đóng QC bằng UI dump (auto-chain), nên base strategy chỉ cần
    # đồng bộ trạng thái no-fill rồi đứng im trong lúc ad chạy.
    IDLE_DURING_PASSIVE_AD = True
    AD_WEB_ACTIVITIES = (
        "TTLandingPageActivity",
        "TTPlayableLandingPageActivity",
        "TTWebsiteActivity",
        "WebLandPageActivity",
        "AppLovinWebViewActivity",
        "sg.bigo.ads.controller.form.AdFormActivity",
    )
    # Ngưỡng no-fill: bấm claim mà không thấy activity QC trong 120s. Đây KHÔNG
    # phải timeout playable — QC không tự đóng, cần bấm skip sau khi có thưởng.
    REWARD_WAIT = 120.0
    STORE_ACTIVITIES = ("com.android.vending", "com.google.android.finsky", "com.xiaomi.market")
    # Skip hiện ở góc trái trên khi playable sang trang 2/2 và hết countdown.
    # Tỷ lệ tính theo frame scrcpy (480x1066), tương đương ~(81,180)/1080x2400.
    SKIP_X_RATIO = 0.075
    SKIP_Y_RATIO = 0.075
    # AppLovin có thêm luồng skip góc trái ở trang 2/2 → CH Play → back → close.
    # Các mạng khác không có luồng đó, nhưng SAU thưởng đều phải bấm nút
    # skip/đóng do UI dump báo (closeButton / m-playable-skip) — QC không tự đóng.
    # Nút close `>`/X góc phải trên không phải lúc nào cũng có text/clickable
    # trong dump (webview); sau thưởng fallback vào vùng góc phải đã quan sát.
    CLOSE_CORNER_FALLBACK = (1005, 159, 69, 69)
    # Sau lần close góc phải đầu, Mintegral hiện CTA giữa playable (Install)
    # đẩy sang CH Play. Dump thường không lấy được text CTA → fallback tọa độ
    # device đã quan sát (center ~[540,1200]).
    CTA_FALLBACK_BOX = (540, 1200, 400, 300)
    SKIP_AFTER = 75.0  # thời điểm dự kiến hết countdown trang 2/2

    # Popup Hộp quà 'Phần thưởng!' (đã quan sát trên thiết bị 1080x2400):
    # nút 'Nhận thưởng' có bounds ~[468,1479][698,1526], center (583,1502).
    # KHÔNG bấm Piggy Bank: nó mở popup 'Thưởng Đặc Biệt' có đồng hồ ~14h,
    # không phải popup thưởng cần lấy.
    # Bounds từ UI dump là toạ độ thiết bị thật. Hai hằng fallback dưới đây
    # quan sát trên máy chuẩn 1080x2400; __init__ scale chúng theo ui_size.
    REF_W = 1080
    REF_H = 2400
    UI_W = REF_W
    UI_H = REF_H
    # Dump UI có thể mất 20-40s trên MIUI khi có sampler chạy song song.
    CHAIN_STAGE_TIMEOUT = 60.0
    # Dwell giả người đặt ở popup Hộp quà, KHÔNG đặt trong video QC.
    CHAIN_DELAY = 12.0

    def __init__(self, vision: Vision, debug: bool = False, **kwargs):
        kwargs.setdefault("package", self.PACKAGE)
        kwargs.setdefault("reward_activity_keys", ())
        kwargs.setdefault("passive_ad_activity_keys", PASSIVE_AD_ACTIVITIES)
        kwargs.setdefault("ad_web_keys", self.AD_WEB_ACTIVITIES)
        kwargs.setdefault("reward_wait", self.REWARD_WAIT)
        self.store_activity_keys = kwargs.pop(
            "store_activity_keys", self.STORE_ACTIVITIES
        )
        self.skip_after = kwargs.pop("skip_after", self.SKIP_AFTER)
        self.skip_x_ratio = kwargs.pop("skip_x_ratio", self.SKIP_X_RATIO)
        self.skip_y_ratio = kwargs.pop("skip_y_ratio", self.SKIP_Y_RATIO)
        self.store_back_delay = kwargs.pop("store_back_delay", 5.0)
        self.max_store_back_retries = kwargs.pop("max_store_back_retries", 3)
        self.skip_retry_interval = kwargs.pop("skip_retry_interval", 10.0)
        self.max_skip_retries = kwargs.pop("max_skip_retries", 3)
        # Thời gian chờ nút close góc phải xuất hiện trong dump sau skip 1.
        # Nếu quá thời gian này mà ad_skip vẫn None (creative không lấy được
        # view nut ">"), bot bam vung goc phai co dinh thay vi cho mai.
        self.skip2_fallback_timeout = kwargs.pop("skip2_fallback_timeout", 15.0)
        self.auto_chain = kwargs.pop("auto_chain", True)
        self.chain_delay = kwargs.pop("chain_delay", self.CHAIN_DELAY)
        self.chain_cooldown = kwargs.pop("chain_cooldown", 90.0)
        self.chain_stage_timeout = kwargs.pop(
            "chain_stage_timeout", self.CHAIN_STAGE_TIMEOUT
        )
        # Kích thước thật của thiết bị (UI dump dùng hệ toạ độ này), ví dụ
        # 720x1600 khi `wm size` override. Không dùng kích thước frame scrcpy.
        self.ui_size = kwargs.pop("ui_size", (self.UI_W, self.UI_H))
        self.UI_W, self.UI_H = self.ui_size
        super().__init__(vision, debug, **kwargs)
        # Các hằng fallback viết theo máy 1080x2400 → toạ độ thiết bị hiện tại.
        self.close_corner_fallback = self._ref_box(self.CLOSE_CORNER_FALLBACK)
        self.cta_fallback_box = self._ref_box(self.CTA_FALLBACK_BOX)
        self.claim_enabled = not self.auto_chain
        self._passive_started_at = 0.0
        self._skip_retries = 0
        self._store_seen = False
        self._store_at = 0.0
        self._store_back_retries = 0
        # QC không tự đóng: sau 'you have been rewarded' phải bấm skip/đóng.
        # Lưu cờ "đã thấy thưởng" vì text đó có thể biến mất trước lần dump sau.
        self._reward_seen_at = 0.0
        self._reward_skip_retries = 0
        # Mintegral có creative cần bấm close 2 lần: nhớ bounds lần đầu và bấm
        # lại cùng tọa độ nếu dump sau không còn thấy node đó.
        self._reward_skip_box: Optional[tuple[int, int, int, int]] = None
        self._store_close_retries = 0
        self._cta_retries = 0
        # Tốc độ phát 3.0x: video kết thúc → popup thưởng tự mở, không cần
        # bấm vào hình hộp quà trên feed.
        self._speed_at = 0.0
        self._speed_emitted = False
        self._chain_stage = 0          # 0 = chờ popup Hộp quà, 1 = chờ bấm Nhận thưởng
        self._chain_at = 0.0
        self._chain_due = 0.0
        self._chain_until = 0.0
        # Do app set FLAG_SECURE (scrcpy trả frame đen), CLI cấp trạng thái UI
        # qua uiautomator dump. Strategy chỉ đọc, không tự gọi Accessibility.
        self.ui_state: dict = {}
        self._network: AdNetworkProfile = UNKNOWN_NETWORK

    def _network_for(self, foreground: str) -> AdNetworkProfile:
        return classify_ad_network(foreground)

    def _ref_box(self, bounds: tuple[int, int, int, int]):
        """Bounds quan sát ở máy chuẩn 1080x2400 → toạ độ thiết bị hiện tại."""
        x, y, w, h = bounds
        return (
            int(x * self.UI_W / self.REF_W),
            int(y * self.UI_H / self.REF_H),
            max(1, int(w * self.UI_W / self.REF_W)),
            max(1, int(h * self.UI_H / self.REF_H)),
        )

    def _scaled_box(self, frame, bounds: tuple[int, int, int, int]):
        h, w = frame.shape[:2] if frame is not None else (1066, 480)
        dx, dy, dw, dh = bounds
        return (
            int(w * dx / self.UI_W),
            int(h * dy / self.UI_H),
            max(6, int(w * dw / self.UI_W)),
            max(6, int(h * dh / self.UI_H)),
        )

    def _speed_action(self, frame, state: dict, now: float) -> Optional[Action]:
        """Đặt tốc độ phát 3.0x để popup thưởng tự mở khi hết video."""
        if now - self._speed_at < 5.0:
            return None
        if state.get("speed_menu_open") and state.get("speed_3x"):
            if self._speed_emitted:
                # Đã chọn 3.0x xong → không re-tap nữa; re-tap sau khi dialog
                # đóng có thể rơi vào vùng video và gây pause nhầm.
                return None
            x, y, bw, bh = self._scaled_box(frame, state["speed_3x"])
            self._speed_at = now
            self._speed_emitted = True
            self._mark("tap")
            self._say("chọn tốc độ phát 3.0x")
            return Action("tap", x, y, "tap", "speed_3x", bw, bh)

        value = (state.get("speed_value") or "").lower()
        settings = state.get("speed_settings")
        # Chỉ mở menu Cài đặt khi menu chưa mở — nếu menu đang mở mà thiếu
        # speed_3x thì không nên re-tap ngược để tránh toggle đóng/mở lặp.
        if value and value != "3.0x" and settings and not state.get("speed_menu_open"):
            x, y, bw, bh = self._scaled_box(frame, settings)
            self._speed_at = now
            self._speed_emitted = False
            self._mark("tap")
            self._say("mở Cài đặt tốc độ để chọn 3.0x")
            return Action("tap", x, y, "tap", "speed_settings", bw, bh)
        return None

    def _auto_chain(self, frame, foreground: str, now: float) -> Optional[Action]:
        """Popup Hộp quà 'Phần thưởng!' → bấm 'Nhận thưởng'.

        Không bấm Piggy Bank (popup đó là 'Thưởng Đặc Biệt' có đồng hồ ~14h).
        Chỉ bấm khi CLI thấy package focus + nút Nhận thưởng trong popup Hộp quà.
        bounds UI (device) được scale sang tọa độ frame scrcpy. Không dùng
        Accessibility Service.
        """
        if not self.auto_chain:
            return None
        fg = (foreground or "").lower()
        if not fg or self.package.lower() not in fg:
            self._chain_stage = 0
            return None
        if any(key.lower() in fg for key in self.ad_web_keys):
            return None
        if now < self.no_fill_until or now < self._chain_until:
            return None

        state = self.ui_state or {}
        if state.get("timer_popup"):
            self._say_once(
                "timer_popup", "bỏ qua 'Thưởng Đặc Biệt' (đồng hồ), chỉ lấy Hộp quà"
            )
            return None
        # Khi popup Hộp quà mở, UI hierarchy ẩn luôn tab bar → không thể đọc
        # selected của 'Clip nhanh' tại cùng thời điểm. Package focus + đúng
        # popup 'Phần thưởng!' là gate đủ tin cậy; clip_tab_ok chỉ để tham khảo.
        claim = state.get("gift_claim")
        if not claim:
            # Dump 1s có thể lỗi/trống hoặc popup render chậm. Khi đã đang dwell,
            # không reset stage vì một frame không đọc được; chờ đến due hoặc
            # timeout. Nếu popup thực sự đóng, lần dump kế không có claim sẽ
            # reset sau khi timeout.
            if (
                self._chain_stage == 1
                and now - self._chain_at < self.chain_stage_timeout
            ):
                return None
            # Chưa có popup: nếu tốc độ phát chưa phải 3.0x thì mở menu cài đặt
            # tốc độ rồi chọn 3.0x. Video hết sẽ tự bật popup nhận thưởng; bot
            # không cần bấm vào hình hộp quà trên feed.
            speed_action = self._speed_action(frame, state, now)
            self._chain_stage = 0
            return speed_action

        if self._chain_stage == 0:
            # Nghỉ ngẫu nhiên NGAY TRÊN POPUP, trước khi bấm Nhận thưởng.
            # Không dời khoảng chờ này vào video QC: sau thưởng phải đóng ngay.
            self._chain_stage = 1
            self._chain_at = now
            self._chain_due = now + self.chain_delay * random.uniform(0.8, 1.2)
            return None
        # Dump quá cũ thì bỏ qua, không bấm vào popup đã đóng từ lâu (kể cả
        # đang trong lúc dwell — popup có thể đã biến mất).
        if now - float(state.get("at", now)) > self.chain_stage_timeout:
            self._chain_stage = 0
            return None
        if now < self._chain_due:
            return None

        h, w = frame.shape[:2] if frame is not None else (1066, 480)
        dx, dy, dw, dh = claim
        # scrcpy.tap() nhận tọa độ frame, không phải tọa độ device.
        x = int(w * dx / self.UI_W)
        y = int(h * dy / self.UI_H)
        bw = max(6, int(w * dw / self.UI_W))
        bh = max(6, int(h * dh / self.UI_H))
        self._chain_stage = 0
        self._mark("claim")
        self.pending_reward_at = now
        self.ad_started_at = now
        self._chain_until = now + self.chain_cooldown
        self._reward_seen_at = 0.0
        self._reward_skip_retries = 0
        self._reward_skip_box = None
        self._store_close_retries = 0
        self._cta_retries = 0
        self._say("Hộp quà → Nhận thưởng (auto)")
        return Action("tap", x, y, "claim", "gift_claim", bw, bh)

    def _close_detection(self, frame, bounds: tuple[int, int, int, int]) -> Detection:
        """bounds UI (device) → Detection trên frame scrcpy."""
        h, w = frame.shape[:2] if frame is not None else (1066, 480)
        dx, dy, dw, dh = bounds
        return Detection(
            "close",
            int(w * dx / self.UI_W),
            int(h * dy / self.UI_H),
            max(6, int(w * dw / self.UI_W)),
            max(6, int(h * dh / self.UI_H)),
            0.95,
        )

    def _ui_close(self, frame, now: float) -> Optional[Detection]:
        """Nút đóng QC từ dump tươi (frame scrcpy đen do FLAG_SECURE)."""
        state = self.ui_state or {}
        bounds = state.get("ad_skip")
        if not bounds or now - float(state.get("at", now)) > self.chain_stage_timeout:
            return None
        return self._close_detection(frame, bounds)

    def _reward_close_bounds(
        self,
        state: dict,
        now: float,
    ) -> Optional[tuple[int, int, int, int]]:
        """Bounds close sau thưởng: dump tươi → latch → fallback cố định."""
        fresh = state.get("ad_skip")
        if fresh and now - float(state.get("at", now)) <= self.chain_stage_timeout:
            return fresh
        # Mintegral có creative bấm close lần 1 xong node biến mất nhưng vẫn cần
        # bấm lần 2 cùng chỗ — dùng bounds đã latch trong cùng lượt QC.
        if (
            self._reward_skip_box
            and self._reward_seen_at
            and now - self._reward_seen_at <= self.chain_stage_timeout
        ):
            return self._reward_skip_box
        # Đã thấy thưởng nhưng dump (tươi) không thấy node: vẫn bấm vùng góc
        # phải (nút `>` không nhãn / không clickable trong hierarchy).
        at = state.get("at")
        dump_fresh = at is None or now - float(at) <= self.chain_stage_timeout
        if self._reward_seen_at and now - self._reward_seen_at <= self.chain_stage_timeout and dump_fresh:
            return self.close_corner_fallback
        return None

    def decide(self, frame, foreground: str = "") -> Optional[Action]:
        now = time.monotonic()
        state = self.ui_state or {}
        fg = (foreground or "").lower()
        in_ad = bool(fg) and any(
            key.lower() in fg for key in self.passive_ad_activity_keys
        )
        in_store = bool(fg) and any(
            key.lower() in fg for key in self.store_activity_keys
        )

        # Skip góc trái đẩy sang CH Play. Không bấm gì trên store; chỉ back()
        # sau khi trang store kịp mở để quay lại đúng trang quảng cáo.
        if in_store:
            if not self._store_seen:
                self._store_seen = True
                self._store_at = now
                self._store_back_retries = 0
                # Sau thưởng: giữ đếm close qua nhiều lần store → back → QC.
                # Trước thưởng (AppLovin) mỗi lượt store là một chu trình mới.
                if not self._reward_seen_at:
                    self._store_close_retries = 0
                self._say("skip → CH Play → chờ back()")
            if (
                now - self._store_at >= self.store_back_delay
                and self._store_back_retries < self.max_store_back_retries
                and self._ready("flow", 3.0)
            ):
                # Chỉ mark "flow" để chính back() này không tự chặn lần sau.
                # Đừng mark "ad": stealth_kind="flow" đã tách nhịp khỏi 35s của close.
                self._mark("flow")
                self._store_back_retries += 1
                return Action("back", reason="store_back", stealth_kind="flow")
            if self._store_back_retries >= self.max_store_back_retries:
                self._say_once(
                    "store_back_limit",
                    "CH Play không thoát sau 3 lần back, bỏ qua chu trình này",
                )
            return None

        if in_ad:
            # Giữ base strategy đồng bộ trạng thái QC/no-fill trong lúc ad chạy.
            super().decide(frame, foreground)
            self._chain_stage = 0
            network = self._network_for(foreground)
            self._network = network

            if self._store_seen:
                # Về lại trang quảng cáo. Thời gian dwell đã đặt ở popup Hộp
                # quà, nên đóng ngay ở đây bằng nhịp flow (không chờ 35s trong
                # video). Không mở ad_context_until: heuristic X chỉ dùng ở
                # nhánh AppLovin trước thưởng, không mang sang feed.
                reward_flow = bool(self._reward_seen_at)
                closes: list[Detection] = []
                if reward_flow:
                    # Sau thưởng chỉ bấm nút góc phải từ dump/bounds đã latch.
                    # Heuristic giữa playable là CTA mở CH Play → lặp vô hạn.
                    bounds = self._reward_close_bounds(state, now)
                    if bounds:
                        closes.append(self._close_detection(frame, bounds))
                else:
                    if self._network.pre_reward_store_flow:
                        closes = list(self.vision.match(frame, "close"))
                        if frame is not None:
                            closes += self.vision.detect_close_heuristic(frame)
                    ui_close = self._ui_close(frame, now)
                    if ui_close is not None:
                        closes.append(ui_close)
                if (
                    closes
                    and self._store_close_retries < self._network.max_close_attempts
                    and self._ready("flow", 3.0)
                ):
                    close = max(closes, key=lambda d: d.confidence)
                    self._mark("flow")
                    self._store_seen = False
                    self._store_close_retries += 1
                    self._skip_retries = self.max_skip_retries
                    if reward_flow:
                        # Đóng QC lần cuối (sau CH Play → back → QC): kết thúc
                        # chuỗi thưởng. Đánh dấu xong để các nhánh close/CTA dưới
                        # không còn phản hồi lại cho tới reward mới.
                        self._reward_skip_retries = self.max_skip_retries
                        self._reward_seen_at = 0.0
                        # Close xong QC → cho phép task tiếp tục ngay,
                        # không bị khoá 90s của _chain_until.
                        self._chain_until = 0.0
                        self._chain_stage = 0
                    return Action(
                        "tap", close.x, close.y, "flow", "close_after_store",
                        close.w, close.h,
                    )
                return None

            # QC không tự đóng: sau 'you have been rewarded' bấm nút skip/đóng
            # do CLI đọc từ UI dump. Text thưởng có thể biến mất ở dump sau,
            # nên latch lại cho tới khi QC thực sự rời đi.
            if state.get("ad_rewarded") and self._reward_skip_retries < 2:
                self._reward_seen_at = now
                fresh = state.get("ad_skip")
                if fresh and now - float(state.get("at", now)) <= self.chain_stage_timeout:
                    # Lưu bounds lần đầu: dump sau có thể mất node dù vẫn cần
                    # bấm lại (Mintegral đôi khi cần 2 lần).
                    self._reward_skip_box = fresh
                self._say_once("reward_seen", "QC báo đã thưởng → tìm nút skip")
            bounds = self._reward_close_bounds(state, now)
            if (
                self._reward_seen_at
                and bounds
                and self._reward_skip_retries == 0
                and self._ready("flow", 3.0)
            ):
                self._mark("flow")
                self._reward_skip_retries = 1
                x, y, bw, bh = self._scaled_box(frame, bounds)
                self._say(f"QC đã thưởng → bấm skip/đóng ({x},{y})")
                return Action("tap", x, y, "flow", "skip_after_reward", bw, bh)

            # Bước 2: đã skip 1 lần nhưng CTA giữa playable chưa hiện ra
            # (dump không có ad_cta) → bấm close góc phải lần 2 để CTA hiện ra.
            if (
                self._reward_skip_retries == 1
                and not self._store_seen
                and not state.get("ad_cta")
                and network.double_close_after_cta
                and self._ready("flow", 3.0)
            ):
                # Ưu tiên bấm nút close góc phải từ dump (ad_skip).
                bounds = state.get("ad_skip")
                if bounds:
                    self._mark("flow")
                    self._reward_skip_retries = self.max_skip_retries
                    # Close #2 xong → cho phép task tiếp tục ngay, không khoá 90s.
                    self._chain_until = 0.0
                    self._chain_stage = 0
                    x, y, bw, bh = self._scaled_box(frame, bounds)
                    self._say(f"Close góc phải lần 2 ({x},{y})")
                    return Action("tap", x, y, "flow", "close_after_store", bw, bh)

                # Fallback: đã chờ quá skip2_fallback_timeout mà ad_skip vẫn
                # không hiện trong dump (creative không lấy được view nút '>').
                # Bấm vùng góc phải cố định thay vì chờ mãi.
                if (
                    self._reward_seen_at
                    and now - self._reward_seen_at >= self.skip2_fallback_timeout
                ):
                    self._mark("flow")
                    self._reward_skip_retries = self.max_skip_retries
                    self._chain_until = 0.0
                    self._chain_stage = 0
                    x, y, bw, bh = self._scaled_box(frame, self.close_corner_fallback)
                    self._say(
                        f"Fallback close góc phải sau {self.skip2_fallback_timeout:.0f}s "
                        f"({x},{y})"
                    )
                    return Action("tap", x, y, "flow", "close_after_store", bw, bh)

                # Chưa đến giờ fallback và ad_skip chưa hiện → chờ.
                return None

            # Bước 3: đã close 2 lần và CTA giữa playable hiện ra trong dump
            # → bấm CTA để vào CH Play. Chỉ bấm tối đa max_playable_cta_taps lần.
            if (
                self._reward_seen_at
                and self._reward_skip_retries >= 2
                and not self._store_seen
                and state.get("ad_cta")
                and network.double_close_after_cta
                and self._cta_retries < network.max_playable_cta_taps
                and self._ready("flow", 3.0)
            ):
                self._mark("flow")
                self._cta_retries += 1
                cta_box = state.get("ad_cta")
                if not cta_box and network.cta_fallback_box:
                    cta_box = self._ref_box(network.cta_fallback_box)
                if not cta_box:
                    cta_box = self.cta_fallback_box
                x, y, bw, bh = self._scaled_box(frame, cta_box)
                self._say(f"CTA playable → CH Play ({x},{y})")
                return Action("tap", x, y, "flow", "playable_cta", bw, bh)

            if not self._passive_started_at:
                self._passive_started_at = now
                self._skip_retries = 0
                self._reward_seen_at = 0.0
                self._reward_skip_retries = 0

            is_applovin = network.pre_reward_store_flow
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
            self._store_back_retries = 0
        self.ad_context_until = 0.0
        self._passive_started_at = 0.0
        self._skip_retries = 0
        # Chỉ reset _reward_seen_at khi nút close góc phải đã biến mất
        # (QC đã đóng thực sự). Nếu nút vẫn còn, giữ lại để bước 2
        # có thể chạy ở frame sau ngay cả khi dump mất text "ad_rewarded".
        if not state.get("ad_skip"):
            self._reward_seen_at = 0.0
        self._reward_skip_box = None
        self._store_close_retries = 0
        self._cta_retries = 0
        # QC đã đóng (sau 2 lần close): reset toàn bộ state thưởng để
        # không còn lặp "tìm nút skip" và _chain_until không khoá 90s.
        # Kiểm tra TRƯỚC khi reset _reward_skip_retries xuống 0 bên dưới.
        # Dấu hiệu QC đã đóng: nút close biến mất khỏi dump (ad_skip=None),
        # bất kể text "ad_rewarded" còn lại hay không.
        if (
            self._reward_skip_retries >= self.max_skip_retries
            and not state.get("ad_skip")
        ):
            self._chain_until = 0.0
            self._chain_stage = 0
        self._reward_skip_retries = 0
        base_action = super().decide(frame, foreground)
        # Base có thể vừa mở ad_context khi thấy close; trên feed StoryBlast đó
        # là nhận nhầm. Đóng lại dù base có action hay không (auto-chain không
        # bao giờ được kế thừa cửa sổ heuristic của QC).
        self.ad_context_until = 0.0
        # Auto-chain chỉ chạy khi base không có action ưu tiên (close/no-fill).
        return base_action or self._auto_chain(frame, foreground, now)
