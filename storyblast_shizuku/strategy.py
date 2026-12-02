"""StoryBlast strategy adapted for Shizuku (no scrcpy frames)."""

from __future__ import annotations

import random
import time
from dataclasses import dataclass
from typing import Optional


@dataclass
class Action:
    kind: str          # "tap" | "back" | "restart"
    x: int = 0
    y: int = 0
    stealth_kind: str = "tap"
    reason: str = ""
    w: int = 0
    h: int = 0


@dataclass(frozen=True)
class AdNetworkProfile:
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
TOPON_PROFILE = AdNetworkProfile(
    "topon",
    activity_keys=("ATPortraitTranslucentActivity", "ATRewardVideoActivity", "smartdigimkt", "secmtp"),
    max_close_attempts=3,
)
AD_NETWORKS = (APPLOVIN_PROFILE, MINTEGRAL_PROFILE, PANGLE_PROFILE, BIGO_PROFILE, TOPON_PROFILE)

PASSIVE_AD_ACTIVITIES = (
    "AppLovinFullscreenActivity",
    "AppLovinFullscreenImmersiveActivity",
    "MBRewardVideoActivity",
    "TTRewardVideoActivity",
    "TTRewardExpressVideoActivity",
    "TTFullScreenVideoActivity",
    "TTFullScreenExpressVideoActivity",
    "TTInterstitialActivity",
    "TTInterstitialExpressActivity",
    "TTAdActivity",
    "ATRewardVideoActivity",
    "ATPortraitTranslucentActivity",
    "RewardExitConfirmDialogActivity",
    "smartdigimkt",
    "secmtp",
    "VungleActivity",
    "InneractiveFullscreenAdActivity",
    "InMobiAdActivity",
    "sg.bigo.ads.api.AdActivity",
    "com.google.android.gms.ads.AdActivity",
    "moloco",
)


def classify_ad_network(foreground: str) -> AdNetworkProfile:
    fg = (foreground or "").lower()
    for profile in AD_NETWORKS:
        if any(key.lower() in fg for key in profile.activity_keys):
            return profile
    return UNKNOWN_NETWORK


class StoryBlastStrategy:
    PACKAGE = "com.story.blast.video.play"
    IDLE_DURING_PASSIVE_AD = True
    AD_WEB_ACTIVITIES = (
        "TTLandingPageActivity",
        "TTPlayableLandingPageActivity",
        "TTWebsiteActivity",
        "TTAppOpenAdActivity",
        "WebLandPageActivity",
        "AppLovinWebViewActivity",
        "sg.bigo.ads.controller.form.AdFormActivity",
    )
    REWARD_WAIT = 120.0
    STORE_ACTIVITIES = ("com.android.vending", "com.google.android.finsky", "com.xiaomi.market")
    SKIP_X_RATIO = 0.075
    SKIP_Y_RATIO = 0.075
    CLOSE_CORNER_FALLBACK = (1005, 159, 69, 69)
    CTA_FALLBACK_BOX = (540, 1200, 400, 300)
    SKIP_AFTER = 75.0
    REF_W = 1080
    REF_H = 2400
    CHAIN_STAGE_TIMEOUT = 60.0
    CHAIN_DELAY = 12.0

    def __init__(self, debug: bool = False, **kwargs):
        self.debug = debug
        self.package = kwargs.pop("package", self.PACKAGE)
        self.passive_ad_activity_keys = kwargs.pop("passive_ad_activity_keys", PASSIVE_AD_ACTIVITIES)
        self.ad_web_keys = kwargs.pop("ad_web_keys", self.AD_WEB_ACTIVITIES)
        self.reward_wait = kwargs.pop("reward_wait", self.REWARD_WAIT)
        self.store_activity_keys = kwargs.pop("store_activity_keys", self.STORE_ACTIVITIES)
        self.skip_after = kwargs.pop("skip_after", self.SKIP_AFTER)
        self.skip_x_ratio = kwargs.pop("skip_x_ratio", self.SKIP_X_RATIO)
        self.skip_y_ratio = kwargs.pop("skip_y_ratio", self.SKIP_Y_RATIO)
        self.store_back_delay = kwargs.pop("store_back_delay", 5.0)
        self.max_store_back_retries = kwargs.pop("max_store_back_retries", 3)
        self.skip_retry_interval = kwargs.pop("skip_retry_interval", 10.0)
        self.max_skip_retries = kwargs.pop("max_skip_retries", 3)
        self.skip2_fallback_timeout = kwargs.pop("skip2_fallback_timeout", 15.0)
        self.auto_chain = kwargs.pop("auto_chain", True)
        self.chain_delay = kwargs.pop("chain_delay", self.CHAIN_DELAY)
        self.chain_cooldown = kwargs.pop("chain_cooldown", 90.0)
        self.chain_stage_timeout = kwargs.pop("chain_stage_timeout", self.CHAIN_STAGE_TIMEOUT)
        self.ui_size = kwargs.pop("ui_size", (self.REF_W, self.REF_H))
        self.UI_W, self.UI_H = self.ui_size
        self.claim_cooldown = kwargs.pop("claim_cooldown", 90.0)
        self.no_fill_limit = kwargs.pop("no_fill_limit", 3)
        self.no_fill_long_backoff = kwargs.pop("no_fill_long_backoff", 300.0)

        self.last_action_at = {}
        self.ad_context_until = 0.0
        self._passive_started_at = 0.0
        self._skip_retries = 0
        self._store_seen = False
        self._store_at = 0.0
        self._store_back_retries = 0
        self._reward_seen_at = 0.0
        self._reward_skip_retries = 0
        self._reward_skip_box = None
        self._store_close_retries = 0
        self._cta_retries = 0
        self._speed_at = 0.0
        self._speed_emitted = False
        self._chain_stage = 0
        self._chain_at = 0.0
        self._chain_due = 0.0
        self._chain_until = 0.0
        self.ui_state = {}
        self._network = UNKNOWN_NETWORK
        self.pending_reward_at = 0.0
        self.ad_started_at = 0.0
        self.no_fill_until = 0.0
        self.no_fill_streak = 0
        self.claim_enabled = not self.auto_chain
        self._pending_event_dump = None

        self.close_corner_fallback = self._ref_box(self.CLOSE_CORNER_FALLBACK)
        self.cta_fallback_box = self._ref_box(self.CTA_FALLBACK_BOX)

    def _ref_box(self, bounds):
        x, y, w, h = bounds
        return (
            int(x * self.UI_W / self.REF_W),
            int(y * self.UI_H / self.REF_H),
            max(1, int(w * self.UI_W / self.REF_W)),
            max(1, int(h * self.UI_H / self.REF_H)),
        )

    def _scaled_box(self, bounds):
        # bounds are device coords; scale to frame? We don't have frame.
        # Return device coords as-is (tap uses device coords via rish input tap).
        return bounds

    def _say(self, msg):
        if self.debug:
            print(f"[strategy] {msg}")

    def _ready(self, key, seconds):
        return time.monotonic() - self.last_action_at.get(key, 0.0) >= seconds

    def _mark(self, key):
        self.last_action_at[key] = time.monotonic()

    def _network_for(self, foreground):
        return classify_ad_network(foreground)

    def _speed_action(self, state, now):
        if now - self._speed_at < 5.0:
            return None
        if state.get("speed_menu_open") and state.get("speed_3x"):
            if self._speed_emitted:
                return None
            box = state["speed_3x"]
            self._speed_at = now
            self._speed_emitted = True
            self._mark("tap")
            self._say("chọn tốc độ phát 3.0x")
            return Action("tap", box[0], box[1], "tap", "speed_3x", box[2], box[3])
        value = (state.get("speed_value") or "").lower()
        settings = state.get("speed_settings")
        if value and value != "3.0x" and settings and not state.get("speed_menu_open"):
            self._speed_at = now
            self._speed_emitted = False
            self._mark("tap")
            self._say("mở Cài đặt tốc độ để chọn 3.0x")
            return Action("tap", settings[0], settings[1], "tap", "speed_settings", settings[2], settings[3])
        return None

    def _auto_chain(self, foreground, now):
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
            return None
        claim = state.get("gift_claim")
        if not claim:
            if self._chain_stage == 1 and now - self._chain_at < self.chain_stage_timeout:
                return None
            speed_action = self._speed_action(state, now)
            self._chain_stage = 0
            return speed_action
        if self._chain_stage == 0:
            self._chain_stage = 1
            self._chain_at = now
            self._chain_due = now + self.chain_delay * random.uniform(0.8, 1.2)
            return None
        if now - float(state.get("at", now)) > self.chain_stage_timeout:
            self._chain_stage = 0
            return None
        if now < self._chain_due:
            return None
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
        return Action("tap", claim[0], claim[1], "claim", "gift_claim", claim[2], claim[3])

    def _reward_close_bounds(self, state, now):
        fresh = state.get("ad_skip")
        if fresh and now - float(state.get("at", now)) <= self.chain_stage_timeout:
            return fresh
        if self._reward_skip_box and self._reward_seen_at and now - self._reward_seen_at <= self.chain_stage_timeout:
            return self._reward_skip_box
        at = state.get("at")
        dump_fresh = at is None or now - float(at) <= self.chain_stage_timeout
        if self._reward_seen_at and now - self._reward_seen_at <= self.chain_stage_timeout and dump_fresh:
            return self.close_corner_fallback
        return None

    def decide(self, foreground: str = "") -> Optional[Action]:
        now = time.monotonic()
        state = self.ui_state or {}
        fg = (foreground or "").lower()
        in_ad = bool(fg) and any(key.lower() in fg for key in self.passive_ad_activity_keys)
        in_store = bool(fg) and any(key.lower() in fg for key in self.store_activity_keys)

        if in_store:
            if not self._store_seen:
                self._store_seen = True
                self._store_at = now
                self._store_back_retries = 0
                if not self._reward_seen_at:
                    self._store_close_retries = 0
                self._say("skip → CH Play → chờ back()")
            if (
                now - self._store_at >= self.store_back_delay
                and self._store_back_retries < self.max_store_back_retries
                and self._ready("flow", 3.0)
            ):
                self._mark("flow")
                self._store_back_retries += 1
                return Action("back", reason="store_back", stealth_kind="flow")
            return None

        if in_ad:
            self._chain_stage = 0
            network = self._network_for(foreground)
            self._network = network

            if self._store_seen:
                reward_flow = bool(self._reward_seen_at)
                closes = []
                if reward_flow:
                    bounds = self._reward_close_bounds(state, now)
                    if bounds:
                        closes.append(bounds)
                else:
                    ui_close = state.get("ad_skip")
                    if ui_close is not None and now - float(state.get("at", now)) <= self.chain_stage_timeout:
                        closes.append(ui_close)
                if (
                    closes
                    and self._store_close_retries < network.max_close_attempts
                    and self._ready("flow", 3.0)
                ):
                    close = closes[0]
                    self._mark("flow")
                    self._store_seen = False
                    self._store_close_retries += 1
                    self._skip_retries = self.max_skip_retries
                    if reward_flow:
                        self._reward_skip_retries = self.max_skip_retries
                        self._reward_seen_at = 0.0
                        self._chain_until = 0.0
                        self._chain_stage = 0
                    return Action("tap", close[0], close[1], "flow", "close_after_store", close[2], close[3])
                return None

            if state.get("ad_rewarded") and self._reward_skip_retries < 2:
                if not self._reward_seen_at:
                    self._pending_event_dump = "reward_detected"
                self._reward_seen_at = now
                fresh = state.get("ad_skip")
                if fresh and now - float(state.get("at", now)) <= self.chain_stage_timeout:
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
                self._say(f"QC đã thưởng → bấm skip/đóng ({bounds[0]},{bounds[1]})")
                return Action("tap", bounds[0], bounds[1], "flow", "skip_after_reward", bounds[2], bounds[3])

            if (
                self._reward_skip_retries == 1
                and not self._store_seen
                and self._ready("flow", 3.0)
            ):
                bounds = state.get("ad_skip")
                dump_age = int(now - float(state.get("at", now)))
                waited = int(now - self._reward_seen_at) if self._reward_seen_at else -1
                has_cta = bool(state.get("ad_cta"))
                self._say_once(
                    "skip2_state",
                    f"skip2 chờ: net={network.name} ad_skip={bool(bounds)} "
                    f"ad_cta={has_cta} dump_age={dump_age}s "
                    f"waited={waited}s/{int(self.skip2_fallback_timeout)}s",
                )

                # Có nút close rõ ràng từ dump: bấm lần 2 an toàn cho mọi mạng.
                if bounds:
                    self._mark("flow")
                    self._reward_skip_retries = self.max_skip_retries
                    self._chain_until = 0.0
                    self._chain_stage = 0
                    self._say(f"Close góc phải lần 2 ({bounds[0]},{bounds[1]}) net={network.name}")
                    return Action("tap", bounds[0], bounds[1], "flow", "close_after_store", bounds[2], bounds[3])

                # Tách close lần 2 khỏi chờ CTA: sau timer, ưu tiên đóng lần 2 rồi
                # mới xét CTA ở vòng sau. Tránh kẹt khi CTA không có trong dump.
                if (
                    self._reward_seen_at
                    and now - self._reward_seen_at >= self.skip2_fallback_timeout
                ):
                    self._mark("flow")
                    self._reward_skip_retries = self.max_skip_retries
                    self._chain_until = 0.0
                    self._chain_stage = 0
                    x, y, bw, bh = self.close_corner_fallback
                    self._pending_event_dump = "skip2_fallback"
                    self._say(
                        f"Fallback close góc phải sau {self.skip2_fallback_timeout:.0f}s "
                        f"({x},{y}) net={network.name} ad_cta={has_cta}"
                    )
                    return Action("tap", x, y, "flow", "close_after_store", bw, bh)

                # CTA đã hiện nhưng chưa đến timer close 2: với Mintegral, ưu tiên
                # close 2 theo timer để không kẹt khi CTA là phần tử gây nhiễu.
                if has_cta and network.double_close_after_cta:
                    self._say_once("skip2_wait_timer", f"skip2 có CTA nhưng chờ timer close 2 net={network.name}")
                    return None

                if network.double_close_after_cta:
                    self._say_once("skip2_wait_cta", f"skip2 chờ CTA/close net={network.name}")
                return None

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
                self._say(f"CTA playable → CH Play ({cta_box[0]},{cta_box[1]})")
                return Action("tap", cta_box[0], cta_box[1], "flow", "playable_cta", cta_box[2], cta_box[3])

            if not self._passive_started_at:
                self._passive_started_at = now
                self._skip_retries = 0
                # Chỉ reset trạng thái thưởng nếu đã hết hạn; tránh mất skip 2 khi
                # dump bị trễ/rỗng trong lúc chuyển trạng thái quảng cáo.
                if not self._reward_seen_at or now - self._reward_seen_at > self.chain_stage_timeout:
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
                h, w = self.ui_size[1], self.ui_size[0]
                x = int(w * self.skip_x_ratio)
                y = int(h * self.skip_y_ratio)
                self._say(f"AppLovin → skip góc trái ({x},{y})")
                return Action("tap", x, y, "flow", "passive_skip", 40, 40)
            return None

        # Rời khỏi quảng cáo về app
        if self._store_seen:
            self._store_seen = False
            self._store_back_retries = 0
        self._passive_started_at = 0.0
        self._skip_retries = 0

        # Không reset reward_seen_at quá sớm: dump có thể trễ/rỗng một nhịp.
        ad_skip_now = state.get("ad_skip")
        if not ad_skip_now:
            if self._reward_seen_at and now - self._reward_seen_at <= self.chain_stage_timeout:
                # Giữ trạng thái thưởng để có thể xử lý skip 2 khi QC vẫn còn/hiện lại.
                self._say_once(
                    "reward_grace",
                    f"giữ reward_seen_at ({int(now - self._reward_seen_at)}s) dù ad_skip mất tạm thời",
                )
            else:
                self._reward_seen_at = 0.0
                self._reward_skip_retries = 0
        else:
            # Nút close còn hiện: giữ reward_seen_at để bước tiếp theo xử lý.
            pass

        self._reward_skip_box = None
        self._store_close_retries = 0
        self._cta_retries = 0
        if (
            self._reward_skip_retries >= self.max_skip_retries
            and not ad_skip_now
            and (not self._reward_seen_at or now - self._reward_seen_at > self.chain_stage_timeout)
        ):
            self._chain_until = 0.0
            self._chain_stage = 0
            self._reward_skip_retries = 0

        # Auto-chain
        return self._auto_chain(foreground, now)

    def note_result(self, action: Action, success: bool) -> None:
        if not success:
            self.last_action_at[action.stealth_kind] = 0.0
            self.last_action_at[action.reason] = 0.0
            if action.reason == "skip_after_reward":
                self._reward_skip_retries = max(0, self._reward_skip_retries - 1)
            if action.reason == "close_after_store":
                self._store_close_retries = max(0, self._store_close_retries - 1)
            if action.reason == "playable_cta":
                self._cta_retries = max(0, self._cta_retries - 1)
            if action.reason in ("speed_settings", "speed_3x"):
                self._speed_at = 0.0
            if action.reason == "gift_claim":
                self._chain_until = 0.0
                self._chain_stage = 1
                self._chain_at = time.monotonic()
                self._chain_due = self._chain_at
                self.pending_reward_at = 0.0
                self.ad_started_at = 0.0
            self._say(f"thất bại: {action.reason}")
        if action.kind == "restart":
            self.pending_reward_at = 0.0
            self.no_fill_until = 0.0
            self.no_fill_streak = 0
            self.ad_context_until = 0.0
            self.ad_started_at = 0.0

    def _say_once(self, key, message, interval=10.0):
        now = time.monotonic()
        if not hasattr(self, "_last_say_at"):
            self._last_say_at = {}
        if now - self._last_say_at.get(key, 0.0) < interval:
            return
        self._last_say_at[key] = now
        self._say(message)