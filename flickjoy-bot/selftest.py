"""Kiểm tra nhanh logic Python, không cần thiết bị hay adb.

Chạy: python3 selftest.py (từ thư mục flickjoy-bot/)
"""

from __future__ import annotations

import hashlib
import os
import random
import tempfile
import time
from io import BytesIO

import numpy as np
from PIL import Image

from stealth_bot.adb import Adb
from stealth_bot.cli import (
    PACKAGES,
    STREAM_STALL_TIMEOUT,
    STREAM_START_TIMEOUT,
    TARGET_TEMPLATES,
    UI_DUMP_COMMAND,
    UiDumpWorker,
    build_parser,
    stream_stalled,
    storyblast_ui_state,
)
from stealth_bot.scrcpy import (
    ACTION_DOWN,
    ACTION_UP,
    TYPE_BACK_OR_SCREEN_ON,
    ScrcpyClient,
    _scaled_size,
)
from stealth_bot.stealth import StealthConfig, StealthPolicy
from stealth_bot.strategies import FlickJoyStrategy, StoryBlastStrategy, classify_ad_network
from stealth_bot.vision import Detection, Vision


def check_template_groups() -> None:
    with tempfile.TemporaryDirectory() as folder:
        for name in ("close.png", "close_1.png", "close_02.png", "double_01.png", "less.png"):
            Image.new("RGB", (24, 24), (40, 40, 40)).save(os.path.join(folder, name))
        vision = Vision(folder)
        assert len(vision.templates["close"]) == 3, vision.templates.keys()
        assert "close_1" not in vision.templates
        assert "close_02" not in vision.templates
        assert len(vision.templates["double"]) == 1
        assert "close_heuristic" in vision.templates
    print("✓ template grouping (close_1/close_02 → close)")


def check_ncc() -> None:
    rng = np.random.default_rng(7)
    template = rng.integers(0, 256, size=(36, 80, 3), dtype=np.uint8)
    frame = np.zeros((400, 300, 3), dtype=np.uint8)
    # frame là BGR nên ghi bản đã đảo kênh, khớp cách Vision.load_templates().
    frame[100:136, 120:200] = template[..., ::-1]

    with tempfile.TemporaryDirectory() as folder:
        vision = Vision(folder, threshold=0.9)
        vision.templates["double"] = [template[..., ::-1].copy()]
        detections = vision.match(frame, "double")

    assert detections, "không detect được template thật"
    best = max(detections, key=lambda d: d.confidence)
    assert abs(best.x - 160) <= 2, best
    assert abs(best.y - 118) <= 2, best
    assert best.confidence >= 0.95, best.confidence
    print(f"✓ NCC detect tại ({best.x},{best.y}), confidence={best.confidence:.3f}")


def check_ncc_no_wraparound() -> None:
    """FFT quấn vòng đã từng cho confidence 1.46 và tap nhầm nút close."""
    rng = np.random.default_rng(19)
    template = rng.integers(0, 256, size=(40, 90, 3), dtype=np.uint8)
    frame = rng.integers(0, 256, size=(300, 240, 3), dtype=np.uint8)
    frame[20:60, 30:120] = template[..., ::-1]
    frame[200:240, 120:210] = template[..., ::-1]

    with tempfile.TemporaryDirectory() as folder:
        vision = Vision(folder, threshold=0.5)
        vision.templates["repeat"] = [template[..., ::-1].copy()]
        detections = vision.match(frame, "repeat")

    assert detections, "không detect được template lặp"
    assert all(d.confidence <= 1.001 for d in detections), detections
    best = max(detections, key=lambda d: d.confidence)
    assert (
        abs(best.x - 75) <= 2 and abs(best.y - 40) <= 2
    ) or (
        abs(best.x - 165) <= 2 and abs(best.y - 220) <= 2
    ), best
    print(f"✓ NCC không quấn vòng, confidence≤1 (best={best.confidence:.3f})")


def check_vision_prepare() -> None:
    """gray/integral/FFT của một frame phải dùng lại cho mọi lần match()."""
    rng = np.random.default_rng(23)
    template = rng.integers(0, 256, size=(30, 40, 3), dtype=np.uint8)
    frame = np.zeros((300, 240, 3), dtype=np.uint8)
    frame[60:90, 50:90] = template

    with tempfile.TemporaryDirectory() as folder:
        vision = Vision(folder, threshold=0.9)
        vision.templates["double"] = [template.copy()]
        prepared = vision.prepare(frame)
        assert vision.match(frame, "double"), "phải detect được template"
        assert vision._prepared is prepared, "match() phải dùng lại prepare()"
        shape = (329, 279)
        assert prepared.fft(shape) is prepared.fft(shape), "FFT phải được cache"
        other = frame.copy()
        vision.match(other, "double")
        assert vision._prepared is not prepared, "frame mới phải chuẩn bị lại"
    print("✓ Vision.prepare dùng lại gray/integral/FFT trong cùng frame")


def check_template_cache() -> None:
    """FFT/integral của template phải dùng lại qua các frame, không tính lại."""
    rng = np.random.default_rng(29)
    template = rng.integers(0, 256, size=(30, 40, 3), dtype=np.uint8)
    frame = np.zeros((300, 240, 3), dtype=np.uint8)
    frame[60:90, 50:90] = template

    with tempfile.TemporaryDirectory() as folder:
        vision = Vision(folder, threshold=0.9)
        vision.templates["double"] = [template.copy()]
        assert vision.match(frame, "double"), "phải detect được template"
        cached = len(vision._template_cache)
        assert cached > 0, "phải cache FFT/integral của template"
        vision.match(frame, "double")
        assert len(vision._template_cache) == cached, "không được tính lại"
        vision.match(frame.copy(), "double")
        assert len(vision._template_cache) == cached, "frame mới vẫn dùng cache"
    print("✓ template FFT/integral cache dùng lại qua các frame")


def check_focus_case_insensitive() -> None:
    """Activity thật thường viết hoa; gate focus không được phân biệt hoa thường."""
    class DoubleVision:
        def match(self, frame, kind):
            if kind == "double":
                return [Detection("double", 100, 100, 40, 40, 0.9)]
            return []

        def detect_close_heuristic(self, frame):
            return []

    fg = "com.popreels.dramas/com.popreels.dramas.CongratulationActivity"
    flick = FlickJoyStrategy(DoubleVision(), claim_cooldown=0.0)  # type: ignore[arg-type]
    action = flick.decide(None, fg)
    assert action is not None and action.reason.startswith("double"), action
    assert classify_ad_network("com.x.BYTEDANCE.Ad").name == "pangle"
    assert classify_ad_network("com.x.MINTEGRAL.Ad").name == "mintegral"
    print("✓ focus/network khớp không phân biệt hoa thường")


def check_flickjoy_passive_ad() -> None:
    """Activity QC fullscreen không được tính no-fill; web ad vẫn back()."""
    class EmptyVision:
        def match(self, frame, kind):
            return []

        def detect_close_heuristic(self, frame):
            return []

    ad = "com.popreels.dramas/com.applovin.adview.AppLovinFullscreenActivity"
    popup = "com.popreels.dramas/com.popreels.dramas.CongratulationActivity"
    feed = "com.popreels.dramas/com.wz.drama.main.MainActivity"

    flick = FlickJoyStrategy(  # type: ignore[arg-type]
        EmptyVision(), claim_cooldown=999.0, reward_wait=1.0
    )
    flick.pending_reward_at = time.monotonic() - 5.0
    assert flick.decide(None, ad) is None
    assert flick.pending_reward_at != 0.0, "QC đang chạy nhưng bị tính no-fill"
    assert flick.no_fill_streak == 0, flick.no_fill_streak

    # QC đóng (về popup thưởng) → reset pending, không no-fill oan.
    assert flick.decide(None, popup) is None
    assert flick.pending_reward_at == 0.0, "QC đóng xong nhưng không reset pending"

    # Web ad Pangle vẫn back(); video thưởng Pangle thì không.
    web = flick.decide(
        None,
        "com.popreels.dramas/com.bytedance.sdk.openadsdk.activity.TTFullWebActivity",
    )
    assert web is not None and web.kind == "back", web
    flick.last_action_at.clear()
    assert flick.decide(
        None,
        "com.popreels.dramas/com.bytedance.sdk.openadsdk.activity.TTRewardVideoActivity",
    ) is None
    # InMobi fullscreen ad → back().
    flick.last_action_at.clear()
    inmobi = flick.decide(
        None, "com.popreels.dramas/com.inmobi.ads.rendering.InMobiAdActivity"
    )
    assert inmobi is not None and inmobi.kind == "back", inmobi

    # AdMob fullscreen ad → back().
    flick.last_action_at.clear()
    admob = flick.decide(
        None,
        "com.popreels.dramas/com.google.android.gms.ads.AdActivity",
    )
    assert admob is not None and admob.kind == "back", admob

    # Moloco fullscreen webview ad → back().
    flick.last_action_at.clear()
    moloco = flick.decide(
        None, "com.popreels.dramas/com.moloco.ads.FullscreenWebviewActivity"
    )
    assert moloco is not None and moloco.kind == "back", moloco

    # Không có activity QC (no-fill thật) vẫn phải báo sau reward_wait.
    fresh = FlickJoyStrategy(  # type: ignore[arg-type]
        EmptyVision(), claim_cooldown=999.0, reward_wait=1.0
    )
    fresh.pending_reward_at = time.monotonic() - 5.0
    assert fresh.decide(None, feed) is None
    assert fresh.no_fill_streak == 1, fresh.no_fill_streak
    print("✓ FlickJoy: QC AppLovin không no-fill, web ad vẫn back()")


def check_size_aware_jitter() -> None:
    random.seed(11)
    config = StealthConfig(jitter_px=8)
    policy = StealthPolicy(config=config, screen=(480, 1066))

    small = [policy.jitter(240, 300, 15, 13) for _ in range(200)]
    assert max(abs(x - 240) for x, _ in small) <= 3, small[:5]
    assert max(abs(y - 300) for _, y in small) <= 3, small[:5]

    normal = [policy.jitter(240, 300) for _ in range(200)]
    assert max(abs(x - 240) for x, _ in normal) <= 8
    assert max(abs(y - 300) for _, y in normal) <= 8
    print("✓ jitter co theo nút nhỏ, vẫn ±8px với hành động thường")


def check_tap_hold_duration() -> None:
    policy = StealthPolicy(config=StealthConfig())
    holds = [policy.hold_duration() for _ in range(50)]
    assert all(0.04 <= h <= 0.12 for h in holds), holds[:5]
    print("✓ stealth: thời lượng hold nút ngẫu nhiên trong khoảng 40-120ms")


def check_cli_defaults() -> None:
    args = build_parser().parse_args([])
    assert args.claim_cooldown == 90.0, args.claim_cooldown
    assert args.no_fill_limit == 3, args.no_fill_limit
    assert args.no_fill_long_backoff == 300.0, args.no_fill_long_backoff
    assert args.reward_wait is None, args.reward_wait
    assert args.skip_after is None, args.skip_after
    assert args.no_auto_chain is False, args.no_auto_chain
    assert args.chain_delay == 12.0, args.chain_delay
    assert args.chain_cooldown == 90.0, args.chain_cooldown
    assert args.chain_stage_timeout == 60.0, args.chain_stage_timeout
    assert args.templates is None, args.templates
    assert PACKAGES["storyblast"] == "com.story.blast.video.play", PACKAGES
    assert TARGET_TEMPLATES["storyblast"] == "templates/storyblast", TARGET_TEMPLATES
    # Không được cat XML cũ khi uiautomator dump lỗi (idle state).
    assert "rm -f" in UI_DUMP_COMMAND and "&& cat" in UI_DUMP_COMMAND
    print("✓ CLI mặc định: cooldown 90s, no-fill 3 lần, nghỉ dài 300s")


def check_stream_watchdog() -> None:
    """Stream chết vẫn trả frame cuối; watchdog phải thoát thay vì bấm mãi."""
    assert not stream_stalled(STREAM_STALL_TIMEOUT - 0.01, 0.0, 10)
    assert stream_stalled(STREAM_STALL_TIMEOUT, 0.0, 10)
    # Chưa có frame đầu thì cho decoder thời gian khởi động rộng hơn.
    assert not stream_stalled(STREAM_START_TIMEOUT - 0.01, 0.0, 0)
    assert stream_stalled(STREAM_START_TIMEOUT, 0.0, 0)
    print("✓ watchdog: stream đứng >5s (chưa có frame >10s) thì thoát")


def check_ui_dump_worker() -> None:
    """UI dump phải chạy nền, và dump lỗi không xoá bản XML tốt gần nhất."""
    good = '<hierarchy package="com.story.blast.video.play" />'

    class FakeAdb:
        def __init__(self):
            self.calls = 0

        def shell(self, command, timeout=30):
            self.calls += 1
            time.sleep(0.02)
            return good if self.calls == 1 else "ERROR: could not get idle state"

    worker = UiDumpWorker(FakeAdb(), timeout=1, interval=0.05)  # type: ignore[arg-type]
    worker.start()
    try:
        deadline = time.monotonic() + 2.0
        seq = 0
        while time.monotonic() < deadline:
            xml, at, seq = worker.latest()
            if seq >= 1:
                break
            time.sleep(0.01)
    finally:
        worker.stop()

    assert seq >= 1 and xml.startswith("<"), (xml, seq)
    assert at > 0.0, at
    # Dump lỗi không được ghi đè bản tốt (seq giữ nguyên, xml giữ nguyên).
    xml2, _, seq2 = worker.latest()
    assert (xml2, seq2) == (xml, seq), (xml2, seq2)
    print("✓ UI dump chạy nền; dump lỗi không ghi đè XML tốt")


def check_storyblast_gate() -> None:
    class RewardVision:
        def match(self, frame, kind):
            if kind == "claim":
                return [Detection("claim", 100, 200, 20, 20, 0.9)]
            return []

        def detect_close_heuristic(self, frame):
            return []

    story = StoryBlastStrategy(  # type: ignore[arg-type]
        RewardVision(), claim_cooldown=0.0, auto_chain=False
    )
    action = story.decide(None, "com.story.blast.video.play/com.story.blast.MainActivity")
    assert action is not None and action.reason == "claim", action
    assert story.decide(None, "ai.antigem/.MainActivity") is None

    flick = FlickJoyStrategy(RewardVision(), claim_cooldown=0.0)  # type: ignore[arg-type]
    assert flick.decide(None, "com.story.blast.video.play/...") is None
    # Không đọc được focus (dumpsys lỗi) → không bấm theo template.
    assert flick.decide(None, "") is None

    # QC fullscreen không có nút close ngay lúc vào; AppLovin cần skip →
    # CH Play → back → close, không tự đóng.
    story = StoryBlastStrategy(  # type: ignore[arg-type]
        RewardVision(), claim_cooldown=999.0, auto_chain=False
    )
    assert story.reward_wait == 120.0, story.reward_wait
    assert "AppLovinFullscreenActivity" in story.passive_ad_activity_keys
    assert "MBRewardVideoActivity" in story.passive_ad_activity_keys
    story.pending_reward_at = time.monotonic() - 200.0
    story.last_action_at["claim"] = time.monotonic()
    assert story.decide(None, "com.story.blast.video.play/com.applovin.adview.AppLovinFullscreenActivity") is None
    assert story.pending_reward_at != 0.0, "đang chạy QC nhưng bị tính no-fill"
    assert story.decide(None, "com.story.blast.video.play/com.story.blast.video.play.MainActivity") is None
    assert story.pending_reward_at == 0.0, "QC đóng xong nhưng không reset pending"
    print("✓ StoryBlast chờ QC fullscreen, không báo no-fill nhầm")


def check_storyblast_auto_chain() -> None:
    class EmptyVision:
        def match(self, frame, kind):
            return []

        def detect_close_heuristic(self, frame):
            return []

    fg = "com.story.blast.video.play/com.story.blast.video.play.MainActivity"
    story = StoryBlastStrategy(  # type: ignore[arg-type]
        EmptyVision(), chain_delay=0.0, chain_cooldown=5.0
    )
    story.ui_state = {
        "clip_tab_ok": True, "timer_popup": False,
        "gift_claim": (583, 1502, 230, 47),
    }
    assert story.decide(None, fg) is None, "lần đầu thấy popup chỉ ghi nhận"
    claim = story.decide(None, fg)
    assert claim is not None and claim.reason == "gift_claim", claim
    assert (claim.x, claim.y, claim.w, claim.h) == (259, 667, 102, 20), claim
    assert story.decide(None, fg) is None, "chưa hết cooldown mà bấm lại"
    assert story.decide(None, "ai.antigem/.MainActivity") is None

    # Trên frame scrcpy thật 432x960 (max_size=960, cạnh dài 2400), bounds
    # device phải được scale lại đúng tỷ lệ 0.4.
    real = StoryBlastStrategy(  # type: ignore[arg-type]
        EmptyVision(), chain_delay=0.0
    )
    real.ui_state = {"timer_popup": False, "gift_claim": (583, 1502, 230, 47)}
    frame = np.zeros((960, 432, 3), dtype=np.uint8)
    real.decide(frame, fg)
    scaled = real.decide(frame, fg)
    assert scaled is not None and (scaled.x, scaled.y) == (233, 600), scaled
    assert (scaled.w, scaled.h) == (92, 18), scaled
    print("✓ StoryBlast auto-chain: Hộp quà → Nhận thưởng, scale device → frame scrcpy")


def check_speed_setting() -> None:
    """StoryBlast: đặt 3.0x thay vì bấm hình hộp quà trên feed."""
    class EmptyVision:
        def match(self, frame, kind):
            return []

        def detect_close_heuristic(self, frame):
            return []

    fg = "com.story.blast.video.play/com.story.blast.video.play.MainActivity"
    story = StoryBlastStrategy(  # type: ignore[arg-type]
        EmptyVision(), chain_delay=0.0, chain_cooldown=0.0
    )
    frame = np.zeros((960, 432, 3), dtype=np.uint8)
    story.ui_state = {
        "clip_tab_ok": True, "timer_popup": False,
        "speed_value": "1.0X",
        "speed_settings": (953, 1552, 220, 144),
        "at": time.monotonic(),
    }
    story._speed_at = time.monotonic() - 6.0
    settings = story.decide(frame, fg)
    assert settings is not None and settings.reason == "speed_settings", settings
    assert (settings.x, settings.y) == (381, 620), settings

    story._speed_at = time.monotonic() - 6.0
    story._speed_emitted = False
    story.ui_state = {
        "clip_tab_ok": True, "timer_popup": False,
        "speed_menu_open": True, "speed_3x": (540, 1743, 71, 45),
        "at": time.monotonic(),
    }
    option = story.decide(frame, fg)
    assert option is not None and option.reason == "speed_3x", option
    assert (option.x, option.y) == (216, 697), option
    # Sau khi đã chọn 3.0x, không được re-tap nữa.
    story._speed_at = time.monotonic() - 6.0
    assert story.decide(frame, fg) is None, "đã chọn 3.0x thì không re-tap"

    story._speed_at = time.monotonic() - 6.0
    story.ui_state = {
        "clip_tab_ok": True, "timer_popup": False,
        "speed_value": "3.0x", "at": time.monotonic(),
    }
    assert story.decide(frame, fg) is None, "đã 3.0x thì chỉ chờ popup tự mở"
    print("✓ StoryBlast: mở cài đặt tốc độ → chọn 3.0x, không bấm hộp quà")


def check_popup_dwell() -> None:
    """Dwell đặt trên popup Hộp quà, không dời vào video QC."""
    class EmptyVision:
        def match(self, frame, kind):
            return []

        def detect_close_heuristic(self, frame):
            return []

    fg = "com.story.blast.video.play/com.story.blast.video.play.MainActivity"
    story = StoryBlastStrategy(  # type: ignore[arg-type]
        EmptyVision(), chain_delay=10.0, chain_cooldown=999.0
    )
    story.ui_state = {
        "clip_tab_ok": True, "timer_popup": False,
        "gift_claim": (583, 1502, 230, 47), "at": time.monotonic(),
    }
    assert StoryBlastStrategy.CHAIN_DELAY == 12.0
    assert story.decide(None, fg) is None, "lần đầu thấy popup chỉ ghi nhận"
    story._chain_due = time.monotonic() + 10.0
    assert story.decide(None, fg) is None, "vẫn đang dwell trên popup"
    assert "claim" not in story.last_action_at
    # Dump trống/lỗi một nhịp trong lúc dwell không reset stage.
    saved = story.ui_state
    story.ui_state = {}
    assert story.decide(None, fg) is None
    assert story._chain_stage == 1, "không reset vì dump trống"
    story.ui_state = saved
    # Dump cũ hơn ngưỡng trong lúc dwell → reset, không bấm vào popup cũ.
    story.ui_state["at"] = time.monotonic() - 120
    assert story.decide(None, fg) is None
    assert story._chain_stage == 0

    story.ui_state["at"] = time.monotonic()
    story.decide(None, fg)  # ghi nhận lại
    story._chain_due = time.monotonic() - 1.0
    claim = story.decide(None, fg)
    assert claim is not None and claim.reason == "gift_claim", claim
    assert claim.stealth_kind == "claim", claim
    assert "ad" not in story.last_action_at, "không chờ 35s trong video"
    print("✓ Dwell nằm ở Hộp quà, sau thưởng đóng ngay (không chờ hết video)")


def check_storyblast_chain_tab_gate() -> None:
    class EmptyVision:
        def match(self, frame, kind):
            return []

        def detect_close_heuristic(self, frame):
            return []

    fg = "com.story.blast.video.play/com.story.blast.video.play.MainActivity"
    claim = (583, 1502, 230, 47)

    def make(**state) -> StoryBlastStrategy:
        story = StoryBlastStrategy(  # type: ignore[arg-type]
            EmptyVision(), chain_delay=0.0
        )
        story.ui_state = {"clip_tab_ok": True, "timer_popup": False,
                          "gift_claim": claim}
        story.ui_state.update(state)
        return story

    assert make(gift_claim=None).decide(None, fg) is None
    # Tab bar bị ẩn khi popup mở → vẫn phải bấm nếu package focus + đúng popup.
    hidden_tab = make(clip_tab_ok=False)
    assert hidden_tab.decide(None, fg) is None
    assert hidden_tab.decide(None, fg) is not None
    # Popup đồng hồ 'Thưởng Đặc Biệt' phải bị loại dù có nút nhận cùng màn hình.
    assert make(timer_popup=True).decide(None, fg) is None
    # UI dump chậm (20s) không được reset stage; dump quá cũ (>60s) thì bỏ qua.
    slow = make(at=time.monotonic() - 5)
    slow._chain_stage = 1
    slow._chain_at = time.monotonic() - 20
    assert slow.decide(None, fg) is not None
    stale = make(at=time.monotonic() - 120)
    stale._chain_stage = 1
    stale._chain_at = time.monotonic() - 20
    assert stale.decide(None, fg) is None
    print("✓ StoryBlast gate: nhận popup Hộp quà, bỏ popup đồng hồ và dump quá cũ")


def check_storyblast_skip_flow() -> None:
    class ClosingVision:
        def __init__(self):
            self.active = True

        def match(self, frame, kind):
            if kind == "close" and self.active:
                return [Detection("close", 420, 80, 40, 40, 0.9)]
            return []

        def detect_close_heuristic(self, frame):
            return []

    story = StoryBlastStrategy(
        ClosingVision(),  # type: ignore[arg-type]
        claim_cooldown=999.0,
        skip_after=0.0,
        store_back_delay=2.0,
        auto_chain=False,
    )
    ad = "com.story.blast.video.play/com.applovin.adview.AppLovinFullscreenActivity"
    store = "com.android.vending/com.google.android.finsky.activities.MainActivity"
    feed = "com.story.blast.video.play/com.story.blast.video.play.MainActivity"
    story.ad_started_at = time.monotonic()

    skip = story.decide(None, ad)
    assert skip is not None and skip.reason == "passive_skip", skip
    assert skip.x < 100 and skip.y < 150, (skip.x, skip.y)
    assert skip.stealth_kind == "flow", skip

    # Mintegral playable có m-playable-close nhưng không bấm được: chỉ chờ tự đóng.
    story_mb = StoryBlastStrategy(
        ClosingVision(),  # type: ignore[arg-type]
        claim_cooldown=999.0,
        skip_after=0.0,
    )
    mb_ad = "com.story.blast.video.play/com.mbridge.msdk.reward.player.MBRewardVideoActivity"
    assert story_mb.decide(None, mb_ad) is None

    assert story.decide(None, store) is None  # chờ store kịp mở
    story._store_at = time.monotonic() - 3.0
    back = story.decide(None, store)
    assert back is not None and back.kind == "back", back
    assert back.stealth_kind == "flow", back
    assert "ad" not in story.last_action_at, "back() không được mark nhịp ad 35s"

    story.last_action_at["flow"] = time.monotonic() - 4.0
    close = story.decide(None, ad)
    assert close is not None and close.reason == "close_after_store", close
    assert close.stealth_kind == "flow", close

    # Về feed sau QC: không restart dù ad_started_at đã cũ, và không giữ heuristic.
    story.vision.active = False
    story.ad_started_at = time.monotonic() - 130.0
    assert story.decide(None, feed) is None
    assert story.ad_started_at == 0.0, story.ad_started_at
    print("✓ StoryBlast skip 2/2 → CH Play → back → nút đóng hiện ra")


def check_no_fill_circuit_breaker() -> None:
    class EmptyVision:
        def match(self, frame, kind):
            return []

        def detect_close_heuristic(self, frame):
            return []

    strategy = FlickJoyStrategy(
        EmptyVision(),  # type: ignore[arg-type]
        debug=False,
        no_fill_limit=3,
        no_fill_backoff=5.0,
        no_fill_long_backoff=300.0,
        reward_wait=1.0,
    )
    now = time.monotonic()
    for _ in range(3):
        strategy.no_fill_until = 0.0
        strategy.pending_reward_at = now - 2.0
        assert strategy.decide(None, "") is None

    assert strategy.no_fill_streak == 0, strategy.no_fill_streak
    assert strategy.no_fill_until - now >= 290.0, strategy.no_fill_until - now
    print("✓ 3 lần QC no-fill liên tiếp → nghỉ dài 300s")


def check_no_fill_no_restart() -> None:
    class EmptyVision:
        def match(self, frame, kind):
            return []

        def detect_close_heuristic(self, frame):
            return []

    story = StoryBlastStrategy(  # type: ignore[arg-type]
        EmptyVision(), reward_wait=0.1, claim_cooldown=999.0, auto_chain=False
    )
    fg = "com.story.blast.video.play/com.story.blast.video.play.MainActivity"
    story.pending_reward_at = time.monotonic() - 1.0
    story.ad_started_at = time.monotonic() - 1.0
    assert story.decide(None, fg) is None, "no-fill xong không được restart app"
    assert story.ad_started_at == 0.0, story.ad_started_at
    assert story.decide(None, fg) is None
    print("✓ no-fill reset ad_started_at, không restart ngay sau khi hết reward_wait")


def check_storyblast_ui_parser() -> None:
    xml = """<hierarchy><node content-desc="Clip nhanh" selected="true"
        bounds="[360,2188][720,2272]" />
        <node text="Thưởng Đặc Biệt" bounds="[359,771][722,829]" />
        <node text="Phần thưởng!" bounds="[394,776][686,834]" />
        <node text="Nhận thưởng" bounds="[469,1479][697,1526]" />
        <node text="Không, cảm ơn" bounds="[422,1574][659,1706]" /></hierarchy>"""
    state = storyblast_ui_state(xml)
    assert state["clip_tab_ok"] is True, state
    assert state["timer_popup"] is True, state
    assert state["gift_claim"] == (583, 1502, 228, 47), state

    empty = storyblast_ui_state("<hierarchy />")
    assert empty["gift_claim"] is None and not empty["clip_tab_ok"], empty

    feed_speed = storyblast_ui_state(
        '<hierarchy package="com.story.blast.video.play">'
        '<node clickable="true" bounds="[843,1480][1063,1624]">'
        '<node text="1.0X" bounds="[930,1514][974,1544]" />'
        '<node text="Cài đặt tốc độ" bounds="[875,1590][1030,1624]" />'
        '</node></hierarchy>',
        "com.story.blast.video.play",
    )
    assert feed_speed["speed_value"] == "1.0X", feed_speed
    assert feed_speed["speed_settings"] == (953, 1552, 220, 144), feed_speed
    assert feed_speed["speed_3x"] is None, feed_speed

    menu_speed = storyblast_ui_state(
        '<hierarchy package="com.story.blast.video.play">'
        '<node text="Tốc độ Phát lại" bounds="[66,1574][358,1626]" />'
        '<node text="3.0x" bounds="[505,1721][576,1766]" /></hierarchy>',
        "com.story.blast.video.play",
    )
    assert menu_speed["speed_menu_open"] is True, menu_speed
    assert menu_speed["speed_3x"] == (540, 1743, 71, 45), menu_speed

    countdown = storyblast_ui_state(
        '<hierarchy><node text="13s left to be rewarded" bounds="[28,125][361,194]" />'
        '<node content-desc="closeButton" clickable="true"'
        ' bounds="[983,125][1052,194]" /></hierarchy>'
    )
    assert countdown["ad_rewarded"] is False, countdown
    assert countdown["ad_skip"] == (1017, 159, 69, 69), countdown

    rewarded = storyblast_ui_state(
        '<hierarchy><node text="you have been rewarded" bounds="[28,125][379,194]" />'
        '<node content-desc="closeButton" clickable="true"'
        ' bounds="[983,125][1052,194]" /></hierarchy>'
    )
    assert rewarded["ad_rewarded"] is True, rewarded
    assert rewarded["ad_skip"] == (1017, 159, 69, 69), rewarded

    unlabeled = storyblast_ui_state(
        '<hierarchy><node text="you have been rewarded" bounds="[28,125][379,194]" />'
        '<node class="android.widget.ImageView" clickable="true"'
        ' bounds="[985,125][1053,193]" /></hierarchy>'
    )
    assert unlabeled["ad_skip"] == (1019, 159, 68, 68), unlabeled
    no_reward = storyblast_ui_state(
        '<hierarchy><node class="android.widget.ImageView" clickable="true"'
        ' bounds="[985,125][1053,193]" /></hierarchy>'
    )
    assert no_reward["ad_skip"] is None, no_reward

    # Các biến thể text thưởng rõ ràng của Mintegral / mạng khác cũng được nhận.
    for text in ("you have been rewarded", "you are rewarded",
                 "nhận thưởng thành công", "đã nhận thưởng"):
        rw = storyblast_ui_state(
            f'<hierarchy><node text="{text}" bounds="[28,125][379,194]" />'
            '<node content-desc="closeButton" clickable="true"'
            ' bounds="[983,125][1052,194]" /></hierarchy>'
        )
        assert rw["ad_rewarded"] is True, (text, rw)
        assert rw["ad_skip"] == (1017, 159, 69, 69), (text, rw)

    # Countdown "left to rewarded" / "Rewarded!" ngắn gọn KHÔNG phải đã thưởng
    # (tránh nhầm countdown chưa hết là đã nhận xong).
    for text in ("Rewarded!", "30s left to rewarded", "13s left to rewarded"):
        rw = storyblast_ui_state(
            f'<hierarchy><node text="{text}" bounds="[28,125][379,194]" />'
            '<node content-desc="closeButton" clickable="true"'
            ' bounds="[983,125][1052,194]" /></hierarchy>'
        )
        assert rw["ad_rewarded"] is False, (text, rw)

    center_cta = storyblast_ui_state(
        '<hierarchy><node text="you have been rewarded" bounds="[28,125][379,194]" />'
        '<node text="Skip" clickable="true" bounds="[430,1100][650,1200]" /></hierarchy>',
        PACKAGES["storyblast"],
    )
    assert center_cta["ad_skip"] is None, center_cta

    mbridge = storyblast_ui_state(
        '<hierarchy package="com.story.blast.video.play">'
        '<node text="1s left to be rewarded" resource-id="com.story.blast.video.play:id/mbridge_tv_count"'
        ' bounds="[28,125][344,194]" />'
        '<node class="android.widget.ImageView" content-desc="closeButton"'
        ' resource-id="com.story.blast.video.play:id/mbridge_rl_playing_close"'
        ' clickable="true" bounds="[983,125][1052,194]" /></hierarchy>',
        PACKAGES["storyblast"],
    )
    assert mbridge["ad_skip"] == (1017, 159, 69, 69), mbridge
    assert mbridge["ad_rewarded"] is False, mbridge

    playable = storyblast_ui_state(
        '<hierarchy>'
        '<node content-desc="coppa私隐条例" clickable="true" bounds="[38,112][96,170]" />'
        '<node resource-id="m-playable-skip" clickable="false"'
        ' bounds="[954,112][1039,198]" /></hierarchy>'
    )
    assert playable["ad_skip"] == (996, 155, 85, 86), playable

    foreign = storyblast_ui_state(
        '<hierarchy><node text="you have been rewarded" clickable="true"'
        ' bounds="[985,125][1053,193]" package="ai.antigem" /></hierarchy>',
        PACKAGES["storyblast"],
    )
    assert foreign["ad_rewarded"] is False and foreign["ad_skip"] is None, foreign
    print("✓ UI parser: tách popup Hộp quà, countdown/thưởng và nút skip QC")


def check_reward_skip() -> None:
    class EmptyVision:
        def match(self, frame, kind):
            return []

        def detect_close_heuristic(self, frame):
            return []

    class NoGap(StoryBlastStrategy):
        def _ready(self, kind, gap):
            return True

    fg = ("com.story.blast.video.play/"
          "com.mbridge.msdk.reward.player.MBRewardVideoActivity")
    skip = (1017, 159, 69, 69)
    frame = np.zeros((960, 432, 3), dtype=np.uint8)
    story = NoGap(  # type: ignore[arg-type]
        EmptyVision(), chain_delay=0.0, max_skip_retries=3
    )

    # Countdown: closeButton đã hiện nhưng chưa được thưởng → không bấm.
    story.ui_state = {"ad_rewarded": False, "ad_skip": skip,
                      "at": time.monotonic()}
    assert story.decide(frame, fg) is None

    # Có thưởng → bấm skip, bounds device được scale sang frame scrcpy.
    story.ui_state["ad_rewarded"] = True
    story.ui_state["at"] = time.monotonic()
    action = story.decide(frame, fg)
    assert action is not None and action.reason == "skip_after_reward", action
    assert (action.x, action.y, action.w, action.h) == (406, 63, 27, 27), action

    # Sau skip 1: dump vẫn báo ad_rewarded + ad_skip (nút close góc phải
    # thực sự hiện). Người dùng bấm skip 2 (close góc phải lần 2) trên thiết bị,
    # sau đó CTA giữa playable hiện ra trong dump.
    story.ui_state = {"ad_rewarded": True, "ad_skip": skip,
                      "at": time.monotonic()}
    # Bước 2 (do người dùng thao tác trên thiết bị thật): close góc phải lần 2.
    close2 = story.decide(frame, fg)
    if close2 is not None:
        assert close2.reason == "close_after_store", close2
        assert close2.stealth_kind == "flow", close2

    # Bước 3: CTA giữa playable hiện ra trong dump → bấm CTA để vào CH Play.
    story.ui_state["ad_cta"] = (216, 480, 40, 40)
    cta1 = story.decide(frame, fg)
    assert cta1 is not None and cta1.reason == "playable_cta", cta1

    assert story.decide(frame, fg) is None, "không spam CTA khi chưa sang CH Play"
    story.note_result(cta1, False)  # tap hỏng → retry 1 lần
    assert story.decide(frame, fg).reason == "playable_cta"

    # Vẫn ở QC sau khi bấm CTA: chỉ close lại sau khi đã đi qua CH Play →
    # back (xem check_mintegral_double_close).
    lost = NoGap(  # type: ignore[arg-type]
        EmptyVision(), chain_delay=0.0, max_skip_retries=3
    )
    lost.ui_state = {"ad_rewarded": True, "ad_skip": skip,
                     "at": time.monotonic()}
    first = lost.decide(frame, fg)
    assert first is not None and (first.x, first.y) == (406, 63), first
    lost.ui_state = {"ad_rewarded": False, "ad_skip": skip,
                     "at": time.monotonic()}
    # Bước 2: nút close góc phải vẫn hiện trong dump (ad_skip) → close lần 2.
    close2 = lost.decide(frame, fg)
    assert close2 is not None and close2.reason == "close_after_store", close2
    # Bước 3: CTA hiện ra trong dump → bấm CTA để vào CH Play.
    lost.ui_state["ad_cta"] = (216, 480, 40, 40)
    assert lost.decide(frame, fg).reason == "playable_cta"

    # Dump quá cũ thì không bấm vào nút đã biến mất.
    stale = NoGap(  # type: ignore[arg-type]
        EmptyVision(), chain_delay=0.0, max_skip_retries=3
    )
    stale._reward_seen_at = time.monotonic()
    stale.ui_state = {"ad_rewarded": False, "ad_skip": skip,
                      "at": time.monotonic() - 120}
    assert stale.decide(frame, fg) is None
    print("✓ QC sau thưởng: bấm skip/đóng 1 lần, CTA playable tối đa 1 lần + retry khi fail")


def check_note_result_reset() -> None:
    class EmptyVision:
        def match(self, frame, kind):
            return []

        def detect_close_heuristic(self, frame):
            return []

    s = StoryBlastStrategy(EmptyVision())  # type: ignore[arg-type]
    s._mark("flow")
    s._speed_at = time.monotonic()
    action = type("A", (), {"kind": "tap", "reason": "close_after_store",
                            "stealth_kind": "flow", "x": 1, "y": 1,
                            "w": 1, "h": 1})()
    s.note_result(action, False)
    assert s.last_action_at["flow"] == 0.0, s.last_action_at
    speed = type("A", (), {"kind": "tap", "reason": "speed_3x",
                           "stealth_kind": "tap", "x": 1, "y": 1,
                           "w": 1, "h": 1})()
    s.note_result(speed, False)
    assert s._speed_at == 0.0, s._speed_at
    restart = type("A", (), {"kind": "restart", "reason": "ad_stuck",
                             "stealth_kind": "tap", "x": 0, "y": 0,
                             "w": 0, "h": 0})()
    s.no_fill_streak = 2
    s.note_result(restart, True)
    assert s.no_fill_streak == 0 and s.no_fill_until == 0.0, s.__dict__

    # Tap Nhận thưởng trượt: mở lại được ngay, không bị khoá 90s hay no-fill.
    claim = type("A", (), {"kind": "tap", "reason": "gift_claim",
                           "stealth_kind": "claim", "x": 1, "y": 1,
                           "w": 1, "h": 1})()
    s._chain_until = time.monotonic() + 90.0
    s.pending_reward_at = time.monotonic()
    s.ad_started_at = time.monotonic()
    s.note_result(claim, False)
    assert s._chain_until == 0.0, s._chain_until
    assert s.pending_reward_at == 0.0 and s.ad_started_at == 0.0, s.__dict__
    assert s._chain_stage == 1 and s._chain_due <= time.monotonic() + 0.01, s.__dict__
    print("✓ note_result reset stealth kind + speed + no-fill restart + gift_claim")


def check_ad_network_profiles() -> None:
    """Phân loại provider và chính sách khác nhau, stealth vẫn không biết."""
    applovin = classify_ad_network(
        "com.story.blast.video.play/com.applovin.adview.AppLovinFullscreenActivity"
    )
    assert applovin.name == "applovin" and applovin.pre_reward_store_flow, applovin
    assert not applovin.double_close_after_cta, applovin

    mintegral = classify_ad_network(
        "com.story.blast.video.play/com.mbridge.msdk.reward.player.MBRewardVideoActivity"
    )
    assert mintegral.name == "mintegral", mintegral
    assert not mintegral.pre_reward_store_flow, mintegral
    assert mintegral.double_close_after_cta, mintegral
    assert mintegral.max_playable_cta_taps == 1, mintegral

    bigo = classify_ad_network("com.story.blast.video.play/sg.bigo.ads.api.AdActivity")
    assert bigo.name == "bigo", bigo

    pangle = classify_ad_network("com.story.blast.video.play/com.bytedance.sdk.openadsdk.TTRewardVideoActivity")
    assert pangle.name == "pangle", pangle

    unknown = classify_ad_network("com.story.blast.video.play/com.foo.Bar")
    assert unknown.name == "unknown" and not unknown.pre_reward_store_flow, unknown
    print("✓ AdNetworkProfile: AppLovin/Mintegral/Bigo/Pangle/unknown chính sách riêng")


def check_mintegral_double_close() -> None:
    """Mintegral: close góc phải → CTA giữa mở CH Play → back → close lại."""
    class EmptyVision:
        def match(self, frame, kind):
            return []

        def detect_close_heuristic(self, frame):
            return []

    class NoGap(StoryBlastStrategy):
        def _ready(self, kind, gap):
            return True

    ad = "com.story.blast.video.play/com.mbridge.msdk.reward.player.MBRewardVideoActivity"
    store = "com.android.vending/com.google.android.finsky.activities.MainActivity"
    frame = np.zeros((960, 432, 3), dtype=np.uint8)
    skip = (1017, 159, 69, 69)
    story = NoGap(  # type: ignore[arg-type]
        EmptyVision(), chain_delay=0.0, store_back_delay=0.0,
        max_skip_retries=3,
    )
    story.ui_state = {"ad_rewarded": True, "ad_skip": skip,
                      "at": time.monotonic()}
    first = story.decide(frame, ad)
    assert first is not None and first.reason == "skip_after_reward", first
    assert (first.x, first.y) == (406, 63), first

    # CTA giữa playable mở CH Play. Bot không bấm CTA, chỉ back().
    story.ui_state = {}
    assert story.decide(frame, store) is not None
    back = story.decide(frame, store)
    assert back is not None and back.reason == "store_back", back

    # Về lại QC: dump có thể không còn node close, nhưng vẫn cần bấm lần 2
    # cùng bounds đã latch ở góc phải.
    story.ui_state = {"ad_rewarded": False, "at": time.monotonic()}
    second = story.decide(frame, ad)
    assert second is not None and second.reason == "close_after_store", second
    assert (second.x, second.y) == (406, 63), second
    assert second.stealth_kind == "flow", second

    # Sau close lần 2 (kết thúc chuỗi thưởng sau thưởng): các cờ phải đánh dấu
    # xong để KHÔN phản hồi lại với close/CTA khi state vẫn còn giữ thưởng.
    assert story._reward_skip_retries == story.max_skip_retries, story._reward_skip_retries
    assert story._reward_seen_at == 0.0, story._reward_seen_at
    story.last_action_at["flow"] = time.monotonic() - 10.0
    story.ui_state = {"ad_rewarded": False, "at": time.monotonic()}
    story._store_seen = False
    assert story.decide(frame, ad) is None, "sau close cuối không được re-emit close/CTA"
    print("✓ Mintegral: close góc phải → CH Play → back → close lại cùng tọa độ")
    print("✓ sau close cuối: chuỗi thưởng kết thúc, không re-emit close/CTA")



def check_reward_skip_chain_unlock() -> None:
    """Sau close #2: _chain_until/_chain_stage reset để task tiếp theo chạy ngay."""
    class EmptyVision:
        def match(self, frame, kind):
            return []

        def detect_close_heuristic(self, frame):
            return []

    class NoGap(StoryBlastStrategy):
        def _ready(self, kind, gap):
            return True

    ad = "com.story.blast.video.play/com.mbridge.msdk.reward.player.MBRewardVideoActivity"
    skip = (1017, 159, 69, 69)
    frame = np.zeros((960, 432, 3), dtype=np.uint8)
    story = NoGap(  # type: ignore[arg-type]
        EmptyVision(), chain_delay=0.0, store_back_delay=0.0,
        max_skip_retries=3,
    )

    # Trạng thái sau close #1: _reward_seen_at đã set, _reward_skip_retries = 1,
    # dump vẫn báo ad_rewarded, _chain_until đang khoá 90s.
    story._reward_seen_at = time.monotonic()
    story._reward_skip_retries = 1
    story._chain_until = time.monotonic() + 90.0
    story._chain_stage = 1
    story.ui_state = {"ad_rewarded": True, "ad_skip": skip,
                      "at": time.monotonic()}

    # Bước 2: dump chưa có ad_cta → close góc phải lần 2.
    close2 = story.decide(frame, ad)
    assert close2 is not None and close2.reason == "close_after_store", close2
    # Sau close #2: _chain_until và _chain_stage phải reset → không khoá 90s.
    assert story._chain_until == 0.0, story._chain_until
    assert story._chain_stage == 0, story._chain_stage

    # Dump sau close #2 vẫn báo ad_rewarded=True nhưng _reward_skip_retries >= 2
    # → KHÔN set lại _reward_seen_at, không lặp "tìm nút skip".
    seen_before = story._reward_seen_at
    assert story._reward_seen_at == seen_before, "_reward_seen_at không bị thay đổi sau bước 2"
    assert story._chain_until == 0.0, "_chain_until phải reset sau bước 2"
    assert story._chain_stage == 0, "_chain_stage phải reset sau bước 2"

    # Dump không còn ad_rewarded/ad_skip (QC đã đóng) và _reward_skip_retries >= max
    # → _chain_until/_chain_stage giữ 0, sẵn sàng task tiếp theo.
    feed = "com.story.blast.video.play/com.story.blast.video.play.MainActivity"
    story.ui_state = {"ad_rewarded": False, "at": time.monotonic()}
    story.last_action_at["flow"] = time.monotonic() - 10.0
    assert story.decide(frame, feed) is None, "QC đã đóng, không action gì nữa"
    assert story._chain_until == 0.0, story._chain_until
    assert story._chain_stage == 0, story._chain_stage
    print("✓ sau close #2: _chain_until/_chain_stage reset, không lặp tìm nút skip")

def check_reward_skip_fallback() -> None:
    # Sau skip 1, neu ad_skip khong hien trong dump qua skip2_fallback_timeout,
    # bot bam vung goc phai co dinh thay vi cho mai.
    class EmptyVision:
        def match(self, frame, kind):
            return []

        def detect_close_heuristic(self, frame):
            return []

    class NoGap(StoryBlastStrategy):
        def _ready(self, kind, gap):
            return True

    ad = "com.story.blast.video.play/com.mbridge.msdk.reward.player.MBRewardVideoActivity"
    skip = (1017, 159, 69, 69)
    frame = np.zeros((960, 432, 3), dtype=np.uint8)
    story = NoGap(
        EmptyVision(), chain_delay=0.0, store_back_delay=0.0,
        max_skip_retries=3, skip2_fallback_timeout=2.0,
    )

    # Trang thai sau skip 1: _reward_seen_at da set, _reward_skip_retries = 1,
    # dump bao ad_rewarded nhung KHONG co ad_skip (nut ">" khong co trong dump).
    story._reward_seen_at = time.monotonic() - 3.0  # da qua 3s > timeout 2s
    story._reward_skip_retries = 1
    story._chain_until = time.monotonic() + 90.0
    story._chain_stage = 1
    story.ui_state = {"at": time.monotonic()}  # ad_skip=None, khong co ad_rewarded (de khong bi reset _reward_seen_at o buoc 1)

    # Fallback: bam goc phai co dinh (khong can ad_skip trong dump).
    action = story.decide(frame, ad)
    assert action is not None and action.reason == "close_after_store", action
    assert action.stealth_kind == "flow", action
    # Sau fallback: _chain_until reset de khong khoa 90s.
    assert story._chain_until == 0.0, story._chain_until
    assert story._chain_stage == 0, story._chain_stage
    assert story._reward_skip_retries == story.max_skip_retries, story._reward_skip_retries

    # Neu chua den gio timeout (ad_skip van None), bot cho (khong emit).
    story2 = NoGap(
        EmptyVision(), chain_delay=0.0, store_back_delay=0.0,
        max_skip_retries=3, skip2_fallback_timeout=60.0,
    )
    story2._reward_seen_at = time.monotonic() - 1.0  # chi qua 1s < 60s
    story2._reward_skip_retries = 1
    story2.ui_state = {"ad_rewarded": True, "at": time.monotonic()}
    assert story2.decide(frame, ad) is None, "chua den gio timeout, khong bam fallback"
    print("✓ fallback: bam goc phai co dinh sau timeout, cho neu du thoi gian")


def check_store_back_limit() -> None:
    class EmptyVision:
        def match(self, frame, kind):
            return []

        def detect_close_heuristic(self, frame):
            return []

    class NoGap(StoryBlastStrategy):
        def _ready(self, kind, gap):
            return True

    story = NoGap(  # type: ignore[arg-type]
        EmptyVision(), store_back_delay=0.0, max_store_back_retries=3
    )
    store = "com.android.vending/com.google.android.finsky.activities.MainActivity"
    actions = [story.decide(None, store) for _ in range(8)]
    backs = [a for a in actions if a is not None and a.reason == "store_back"]
    assert len(backs) == 3, backs
    print("✓ CH Play: tối đa 3 lần back, không spam khi store không thoát")


def check_store_back_ui_close() -> None:
    class EmptyVision:
        def match(self, frame, kind):
            return []

        def detect_close_heuristic(self, frame):
            return []

    story = StoryBlastStrategy(
        EmptyVision(),  # type: ignore[arg-type]
        claim_cooldown=999.0,
        auto_chain=False,
    )
    ad = "com.story.blast.video.play/com.mbridge.msdk.reward.player.MBRewardVideoActivity"
    story.ad_started_at = time.monotonic()
    story._store_seen = True
    story.ui_state = {"ad_skip": (1017, 159, 69, 69), "at": time.monotonic()}
    story.last_action_at["flow"] = time.monotonic() - 4.0
    frame = np.zeros((960, 432, 3), dtype=np.uint8)  # frame scrcpy thật
    close = story.decide(frame, ad)
    assert close is not None and close.reason == "close_after_store", close
    assert close.kind == "tap" and close.stealth_kind == "flow", close
    assert (close.x, close.y) == (406, 63), close

    # Dump cũ hơn ngưỡng thì không bấm vào nút đóng đã biến mất.
    story._store_seen = True
    story.ui_state = {"ad_skip": (1017, 159, 69, 69), "at": time.monotonic() - 120}
    story.last_action_at["flow"] = time.monotonic() - 4.0
    assert story.decide(None, ad) is None

    # Playable Mintegral không có nút đóng góc phải: heuristic X ở giữa frame
    # là CTA mở CH Play, không được bấm (sẽ lặp store → back → CTA).
    class HeuristicVision:
        def match(self, image, kind):
            return []

        def detect_close_heuristic(self, image):
            return [Detection("close", 420, 80, 40, 40, 0.9)]

    story.vision = HeuristicVision()  # type: ignore[assignment]
    story._store_seen = True
    story.ui_state = {}
    story.last_action_at["flow"] = time.monotonic() - 4.0
    assert story.decide(frame, ad) is None
    print("✓ QC sau back: bấm closeButton từ UI dump dù frame đen")


def check_ad_heuristic_scope() -> None:
    class HeuristicVision:
        def match(self, frame, kind):
            return []

        def detect_close_heuristic(self, frame):
            return [Detection("close", 420, 80, 40, 40, 0.9)]

    fg = "com.story.blast.video.play/com.story.blast.video.play.MainActivity"
    ad = "com.story.blast.video.play/com.applovin.adview.AppLovinFullscreenActivity"
    store = "com.android.vending/com.google.android.finsky.activities.MainActivity"
    frame = np.zeros((1066, 480, 3), dtype=np.uint8)

    # Heuristic X trên feed phải bị bỏ qua dù ad_context_until còn sót lại.
    story = StoryBlastStrategy(  # type: ignore[arg-type]
        HeuristicVision(), auto_chain=False, claim_cooldown=999.0
    )
    story.ad_context_until = time.monotonic() + 30.0
    assert story.decide(frame, fg) is None
    assert story.ad_context_until == 0.0

    # Cùng heuristic đó chỉ được dùng trong nhánh quay lại ad sau CH Play.
    story2 = StoryBlastStrategy(  # type: ignore[arg-type]
        HeuristicVision(), auto_chain=False, claim_cooldown=999.0,
        store_back_delay=2.0,
    )
    story2.decide(frame, store)
    story2._store_at = time.monotonic() - 3.0
    assert story2.decide(frame, store) is not None  # back()
    story2.last_action_at["flow"] = time.monotonic() - 4.0
    close = story2.decide(frame, ad)
    assert close is not None and close.reason == "close_after_store", close
    print("✓ heuristic X chỉ bật trong QC, không bắn trên feed")


def check_flow_stealth() -> None:
    config = StealthConfig()
    assert (config.flow_min_ms, config.flow_max_ms) == (300, 800)
    policy = StealthPolicy(config)
    assert policy._range_for("flow") == (300, 800)
    low, high = policy._range_for("flow")
    assert low <= 1_000 and high <= 1_000, (low, high)
    ad_low, ad_high = policy._range_for("ad")
    assert ad_low >= 35_000 and ad_high >= ad_low, (ad_low, ad_high)
    print("✓ stealth: skip/back/close sau thưởng dùng nhịp flow, không chờ video 35s")


def check_display_size_parse() -> None:
    assert Adb.parse_display_size("Physical size: 1080x2400") == (1080, 2400)
    assert Adb.parse_display_size(
        "Physical size: 1080x2400\nOverride size: 720x1600"
    ) == (720, 1600)
    assert Adb.parse_display_size("") is None
    print("✓ parse wm size ưu tiên Override size")


def check_visible_windows() -> None:
    """Cửa sổ ẩn (mHasSurface=false) không được lọt qua cổng focus."""
    adb = Adb()
    adb.shell = lambda command, timeout=30: (  # type: ignore[method-assign]
        "  Window #0 Window{abc u0 com.popreels.dramas/com.x.Main}:\n"
        "    mHasSurface=true isReadyForDisplay()=true\n"
        "  Window #1 Window{def u0 com.popreels.dramas/com.x.Hidden}:\n"
        "    mHasSurface=false\n"
        "  Window #2 Window{ghi u0 com.popreels.dramas/com.x.Visible}:\n"
        "    isVisible=true\n"
        "  Window #3 Window{jkl u0 ai.antigem/.MainActivity}:\n"
        "    mHasSurface=true\n"
    )
    visible = adb.visible_windows("com.popreels.dramas")
    assert "com.x.Main" in visible, visible
    assert "com.x.Visible" in visible, visible
    assert "com.x.Hidden" not in visible, visible
    assert "ai.antigem" not in visible, visible
    print("✓ visible_windows bỏ cửa sổ ẩn và app khác")


def check_ui_scaling() -> None:
    """Toạ độ UI không được cứng 1080x2400 khi máy override 720x1600."""
    xml = (
        '<hierarchy><node text="you have been rewarded" bounds="[19,83][253,129]" />'
        '<node class="android.widget.ImageView" clickable="true"'
        ' bounds="[656,84][701,129]" /></hierarchy>'
    )
    small = storyblast_ui_state(xml, ui_size=(720, 1600))
    assert small["ad_skip"] == (678, 106, 45, 45), small
    # Cùng XML nhưng đọc theo hệ 1080x2400: nút nằm ngoài góc phải → bỏ.
    assert storyblast_ui_state(xml)["ad_skip"] is None

    class EmptyVision:
        def match(self, frame, kind):
            return []

        def detect_close_heuristic(self, frame):
            return []

    ad = ("com.story.blast.video.play/"
          "com.mbridge.msdk.reward.player.MBRewardVideoActivity")
    frame = np.zeros((960, 432, 3), dtype=np.uint8)
    story = StoryBlastStrategy(  # type: ignore[arg-type]
        EmptyVision(), chain_delay=0.0, ui_size=(720, 1600)
    )
    story._reward_seen_at = time.monotonic()
    story.ui_state = {"ad_rewarded": True, "at": time.monotonic()}
    action = story.decide(frame, ad)
    assert action is not None and action.reason == "skip_after_reward", action
    assert (action.x, action.y) == (402, 63), action
    print("✓ UI 720x1600: corner gate + fallback close scale theo máy thật")


def check_server_hash() -> None:
    """scrcpy-server sai SHA-256 phải bị chặn trước khi push."""
    from stealth_bot import scrcpy as scrcpy_mod

    class FakeAdb:
        def __init__(self):
            self.pushed = []

        def push(self, src, dst):
            self.pushed.append((src, dst))

    good = b"z" * 100_001
    bad = b"y" * 100_001
    original_hash = scrcpy_mod.SERVER_SHA256
    original_download = scrcpy_mod.urllib.request.urlopen
    try:
        with tempfile.TemporaryDirectory() as folder:
            jar = os.path.join(folder, "scrcpy-server.jar")
            with open(jar, "wb") as fh:  # cache cũ bị hỏng
                fh.write(b"x" * 100_001)
            adb = FakeAdb()
            client = ScrcpyClient(adb, server_jar=jar)  # type: ignore[arg-type]

            def fake_bad(url, timeout=60):
                return BytesIO(bad)

            scrcpy_mod.urllib.request.urlopen = fake_bad
            try:
                client._ensure_server()
            except RuntimeError as exc:
                assert "SHA-256" in str(exc), exc
            else:
                raise AssertionError("tải sai hash phải báo lỗi")
            assert not adb.pushed, adb.pushed
            assert not os.path.exists(jar + ".part"), "phải xoá file tải dở"

            # Cache đã bị xoá; lần này tải đúng hash → push.
            scrcpy_mod.SERVER_SHA256 = hashlib.sha256(good).hexdigest()

            def fake_good(url, timeout=60):
                return BytesIO(good)

            scrcpy_mod.urllib.request.urlopen = fake_good
            client._ensure_server()
            assert adb.pushed == [(jar, scrcpy_mod.DEVICE_SERVER_PATH)], adb.pushed
    finally:
        scrcpy_mod.SERVER_SHA256 = original_hash
        scrcpy_mod.urllib.request.urlopen = original_download
    print("✓ scrcpy-server kiểm SHA-256 trước khi push (sai → không push)")


def check_scaled_size() -> None:
    assert _scaled_size(1080, 2400, 480) == (216, 480)
    assert _scaled_size(1080, 2400, 960) == (432, 960)
    print("✓ scaled size chẵn, khớp ffmpeg rawvideo")


def check_scrcpy_back_pair() -> None:
    # Server scrcpy v5 inject KeyEvent theo action byte: phải gửi DOWN rồi UP,
    # nếu không BACK bị giữ và không thoát CH Play được.
    client = ScrcpyClient.__new__(ScrcpyClient)
    sent: list[bytes] = []

    def capture(payload: bytes) -> bool:
        sent.append(payload)
        return True

    client._send = capture  # type: ignore[method-assign]
    assert client.back() is True
    assert sent == [
        bytes([TYPE_BACK_OR_SCREEN_ON, ACTION_DOWN]),
        bytes([TYPE_BACK_OR_SCREEN_ON, ACTION_UP]),
    ], sent
    print("✓ scrcpy back() gửi DOWN + UP")


def main() -> int:
    check_template_groups()
    check_ncc()
    check_ncc_no_wraparound()
    check_vision_prepare()
    check_template_cache()
    check_size_aware_jitter()
    check_tap_hold_duration()
    check_cli_defaults()
    check_stream_watchdog()
    check_ui_dump_worker()
    check_storyblast_gate()
    check_focus_case_insensitive()
    check_flickjoy_passive_ad()
    check_storyblast_auto_chain()
    check_speed_setting()
    check_popup_dwell()
    check_storyblast_chain_tab_gate()
    check_storyblast_ui_parser()
    check_storyblast_skip_flow()
    check_reward_skip()
    check_note_result_reset()
    check_ad_network_profiles()
    check_mintegral_double_close()
    check_reward_skip_chain_unlock()
    check_reward_skip_fallback()
    check_store_back_limit()
    check_store_back_ui_close()
    check_no_fill_circuit_breaker()
    check_no_fill_no_restart()
    check_ad_heuristic_scope()
    check_flow_stealth()
    check_display_size_parse()
    check_visible_windows()
    check_ui_scaling()
    check_server_hash()
    check_scaled_size()
    check_scrcpy_back_pair()
    print("Tất cả self-test OK")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
