"""CLI: python -m stealth_bot --target flickjoy|storyblast (scrcpy bot)"""

from __future__ import annotations

import argparse
import os
import re
import sys
import threading
import time
import xml.etree.ElementTree as ET

from .adb import Adb
from .scrcpy import ScrcpyClient
from .stealth import StealthConfig, StealthPolicy
from .strategies import FlickJoyStrategy, StoryBlastStrategy
from .vision import Vision, imwrite

PACKAGES = {
    "flickjoy": "com.popreels.dramas",
    "storyblast": "com.story.blast.video.play",
}

# Mỗi target có thư mục template riêng để ảnh của app này không làm nhiễu app kia.
TARGET_TEMPLATES = {
    "flickjoy": "templates",
    "storyblast": "templates/storyblast",
}


class _TeeText:
    """Ghi log ra console + file (đơn vị log tập trung của bot)."""

    def __init__(self, *streams) -> None:
        self.streams = streams

    def write(self, text: str) -> int:
        count = 0
        for stream in self.streams:
            count += stream.write(text)
        return count

    def flush(self) -> None:
        for stream in self.streams:
            stream.flush()


_LOG_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "stealth_bot.log")


_BOUNDS_RE = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")
_BOUNDS_RE = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")
# Xóa file cũ trước khi dump và chỉ đọc khi dump vừa thành công: nếu dùng ';'
# thì lỗi "could not get idle state" vẫn để lại XML của màn hình trước đó,
# bot sẽ tưởng popup Hộp quà còn mở / QC chưa thưởng.
UI_DUMP_COMMAND = (
    "rm -f /sdcard/stealth_sb_ui.xml; "
    "uiautomator dump /sdcard/stealth_sb_ui.xml >/dev/null 2>&1 "
    "&& cat /sdcard/stealth_sb_ui.xml"
)
# `uiautomator dump` có thể mất 20–40s trên MIUI; chạy ở thread nền để vòng
# quét frame không bị chặn. Timeout rộng hơn thời gian quan sát được.
UI_DUMP_TIMEOUT = 45

# scrcpy không gửi frame mới khi cáp rút/decoder chết. latest_frame() vẫn trả
# frame cuối, nên phải watchdog thay vì bấm mãi trên ảnh cũ.
STREAM_START_TIMEOUT = 10.0
STREAM_STALL_TIMEOUT = 5.0

# QC (Mintegral, AppLovin, ...) không tự đóng sau khi cộng thưởng. Nút skip
# có thể là content-desc="closeButton" (clickable) hoặc, trong webview playable,
# chỉ có resource-id="m-playable-skip" (clickable=false nhưng tap vẫn chạy).
SKIP_LABEL_KEYS = (
    "closebutton", "close_button", "mbridge_rl_playing_close", "mbridge_close",
    "playable-skip", "playable_close", "playable-close", "m-playable-close",
    "skip", "đóng", "bỏ qua",
)
# Nút đóng không nhãn của QC: góc phải trên. Các hằng dưới là toạ độ trên
# thiết bị chuẩn 1080x2400, được scale theo kích thước thật của máy.
REFERENCE_UI_W = 1080
REFERENCE_UI_H = 2400
CLOSE_CORNER_MIN_X = 900
CLOSE_CORNER_MAX_Y = 260
CLOSE_CORNER_MIN_SIZE = 20
def _is_close_corner(
    box: tuple[int, int, int, int],
    ui_size: tuple[int, int] = (REFERENCE_UI_W, REFERENCE_UI_H),
) -> bool:
    """Nút skip/đóng của QC nằm góc phải trên, quy đổi theo độ phân giải máy."""
    ui_w, ui_h = ui_size
    x, y, w, h = box
    min_size = max(8, int(CLOSE_CORNER_MIN_SIZE * ui_w / REFERENCE_UI_W))
    return (
        x >= int(CLOSE_CORNER_MIN_X * ui_w / REFERENCE_UI_W)
        and y <= int(CLOSE_CORNER_MAX_Y * ui_h / REFERENCE_UI_H)
        and w >= min_size
        and h >= min_size
    )


# CTA giữa playable (Install / Tải về) sau lần close góc phải đầu tiên.
CTA_TEXT_KEYS = (
    "install", "download", "tải về", "cài đặt",
)


REWARD_TEXT_KEYS = (
    "you have been rewarded", "you are rewarded",
    "nhận thưởng thành công", "đã nhận thưởng",
    # Mintegral và một số mạng khác dùng biến thể ngắn / tiếng Anh khác.
    "rewarded", "reward", "thành công", "success", "completed", "hoàn tất",
)


def _bounds_box(value: str) -> tuple[int, int, int, int] | None:
    """Center + kích thước trên device, hoặc None nếu bounds rỗng/hỏng."""
    match = _BOUNDS_RE.match(value)
    if not match:
        return None
    left, top, right, bottom = (int(part) for part in match.groups())
    if right <= left or bottom <= top:
        return None
    return ((left + right) // 2, (top + bottom) // 2, right - left, bottom - top)


def storyblast_ui_state(
    xml: str,
    expected_package: str = "",
    ui_size: tuple[int, int] = (REFERENCE_UI_W, REFERENCE_UI_H),
) -> dict:
    """Đọc UI dump để nhận popup Hộp quà và trạng thái QC (FLAG_SECURE).

    Không phải Accessibility Service: chỉ parse kết quả của lệnh shell
    `uiautomator dump`. `ui_size` là kích thước thật của thiết bị (từ `wm
    size`), dùng để quy đổi vùng góc phải của máy khác 1080x2400. Trả về tab
    đang chọn, popup đồng hồ cần bỏ qua, bounds nút 'Nhận thưởng', cờ QC đã
    cộng thưởng và bounds nút skip/đóng — tất cả dạng (x, y, w, h) trên device.
    """
    state: dict = {
        "clip_tab_ok": False,
        "timer_popup": False,
        "gift_claim": None,
        "ad_rewarded": False,
        "ad_skip": None,
        # Tốc độ phát: đặt 3.0x để video kết thúc và popup thưởng tự mở.
        "speed_value": None,
        "speed_settings": None,
        "speed_menu_open": False,
        "speed_3x": None,
        "ad_cta": None,
    }
    # Dump có thể là của app host nếu nó giành focus lúc uiautomator chạy.
    # Không đọc text/bounds của màn hình khác (dễ tạo tap nhầm trong QC).
    if not xml or (expected_package and expected_package not in xml):
        return state
    try:
        root = ET.fromstring(xml)
    except ET.ParseError:
        return state

    parent = {child: node for node in root.iter() for child in node}
    gift = False
    claim_node = None
    speed_label_node = None
    speed_texts: list[tuple[str, ET.Element]] = []
    cta_candidates: list[tuple[int, int, int, int]] = []
    skip_candidates: list[tuple[int, tuple[int, int, int, int]]] = []
    corner_candidates: list[tuple[int, int, int, int]] = []
    for node in root.iter("node"):
        text = node.get("text", "")
        desc = node.get("content-desc", "")
        rid = node.get("resource-id", "")
        label = f"{desc} {text} {rid}".lower()
        if desc == "Clip nhanh" and node.get("selected") == "true":
            state["clip_tab_ok"] = True
        if "Thưởng Đặc Biệt" in text:
            state["timer_popup"] = True
        if "Phần thưởng" in text:
            gift = True
        if text.strip() == "Nhận thưởng":
            claim_node = node
        if text.strip() == "Cài đặt tốc độ":
            speed_label_node = node
        if text.strip() == "Tốc độ Phát lại":
            state["speed_menu_open"] = True
        if re.fullmatch(r"\d+(?:\.\d+)?[xX]", text.strip()):
            speed_texts.append((text.strip(), node))
            if text.strip().lower() == "3.0x":
                state["speed_3x"] = _bounds_box(node.get("bounds", ""))
        # '13s left to be rewarded' là countdown, KHÔNG phải đã thưởng.
        if any(key in label for key in REWARD_TEXT_KEYS) and \
                "left to be rewarded" not in label:
            state["ad_rewarded"] = True
        box = _bounds_box(node.get("bounds", ""))
        if (
            box
            and "tốc độ" not in label
            and any(key in label for key in CTA_TEXT_KEYS)
            and box[0] > 200
            and box[1] > 300
        ):
            cta_candidates.append(box)
        # Chỉ nhận nút ở góc phải trên. Nút "Skip" giữa playable là CTA mở
        # CH Play, bấm vào đây sẽ lặp vô hạn store → back → skip.
        if box and _is_close_corner(box, ui_size) and any(key in label for key in SKIP_LABEL_KEYS):
            priority = 0 if node.get("clickable") == "true" else 1
            skip_candidates.append((priority, box))
        # Một số creative Mintegral dùng ImageView clickable, không text/desc/id.
        # Chỉ xét khi đã thưởng để không nhầm icon góc phải trên feed.
        if (
            not skip_candidates
            and node.get("clickable") == "true"
            and box
            and _is_close_corner(box, ui_size)
        ):
            corner_candidates.append(box)

    if speed_label_node is not None:
        label_box = _bounds_box(speed_label_node.get("bounds", ""))
        if label_box:
            # Nhãn nằm cạnh số tốc độ trên cùng một overlay. Chọn số gần nhất
            # để không lấy nhầm 3.0x trong menu đang mở ở nơi khác.
            nearest = min(
                speed_texts,
                key=lambda item: abs(
                    (_bounds_box(item[1].get("bounds", "")) or (0, 0, 0, 0))[1]
                    - label_box[1]
                ),
                default=None,
            )
            if nearest:
                state["speed_value"] = nearest[0]
        ancestor = parent.get(speed_label_node)
        while ancestor is not None and ancestor.get("clickable") != "true":
            ancestor = parent.get(ancestor)
        if ancestor is not None:
            state["speed_settings"] = _bounds_box(ancestor.get("bounds", ""))

    if gift and claim_node is not None:
        state["gift_claim"] = _bounds_box(claim_node.get("bounds", ""))
    if cta_candidates:
        cta_candidates.sort(key=lambda b: -(b[2] * b[3]))
        state["ad_cta"] = cta_candidates[0]
    if skip_candidates:
        # Nút clickable (closeButton) được ưu tiên hơnTextView trong webview.
        skip_candidates.sort(key=lambda item: item[0])
        state["ad_skip"] = skip_candidates[0][1]
    elif state["ad_rewarded"] and corner_candidates:
        corner_candidates.sort(key=lambda box: (-box[0], box[1]))
        state["ad_skip"] = corner_candidates[0]
    return state


def stream_stalled(
    now: float, last_frame_at: float, frames_received: int
) -> bool:
    """True khi stream chưa có frame quá lâu hoặc frame cuối đã quá cũ.

    Trước khi có frame đầu, cho thời gian khởi động decoder rộng hơn; sau đó
    chỉ cần vài giây không có frame mới là đủ để kết luận stream đã chết.
    """
    limit = STREAM_STALL_TIMEOUT if frames_received else STREAM_START_TIMEOUT
    return now - last_frame_at >= limit


class UiDumpWorker:
    """Chạy `uiautomator dump` ở thread nền và công bố bản mới nhất.

    `uiautomator dump` trên MIUI mất 20–40s; gọi ngay trong vòng đọc frame sẽ
    chặn bot suốt thời gian đó. Thread này chỉ giữ (xml, at, seq); vòng chính
    đọc bản mới nhất và tự quyết định độ tươi. Dump lỗi không ghi đè bản tốt.
    """

    def __init__(
        self, adb: Adb, timeout: int = UI_DUMP_TIMEOUT, interval: float = 0.5
    ):
        self.adb = adb
        self.timeout = timeout
        self.interval = interval
        self._stop = threading.Event()
        self._lock = threading.Lock()
        self._xml = ""
        self._at = 0.0
        self._seq = 0
        self._thread: threading.Thread | None = None

    def start(self) -> None:
        self._thread = threading.Thread(target=self._run, daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=1.0)

    def _run(self) -> None:
        while not self._stop.is_set():
            try:
                xml = self.adb.shell(UI_DUMP_COMMAND, timeout=self.timeout)
            except Exception:
                xml = ""
            if xml.strip().startswith("<"):
                with self._lock:
                    self._xml = xml
                    self._at = time.monotonic()
                    self._seq += 1
            self._stop.wait(self.interval)

    def latest(self) -> tuple[str, float, int]:
        with self._lock:
            return self._xml, self._at, self._seq


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Stealth bot: scrcpy + NumPy/Pillow, không dùng Accessibility")
    parser.add_argument(
        "--target", choices=("flickjoy", "storyblast"), default="flickjoy"
    )
    parser.add_argument("--serial", default=None, help="adb serial, ví dụ localhost:39771")
    parser.add_argument(
        "--templates", default=None,
        help="thư mục ảnh mẫu (mặc định theo --target; tên file = kind)",
    )
    parser.add_argument("--threshold", type=float, default=0.78)
    parser.add_argument("--max-size", type=int, default=960)
    parser.add_argument("--bitrate", type=int, default=2_000_000)
    parser.add_argument("--fps", type=int, default=24)
    parser.add_argument("--interval", type=float, default=0.08, help="chu kỳ quét frame (giây)")
    parser.add_argument(
        "--claim-cooldown", type=float, default=90.0,
        help="nghỉ tối thiểu giữa 2 lần bấm nhận thưởng/nhân đôi (giây)",
    )
    parser.add_argument(
        "--no-fill-limit", type=int, default=3,
        help="số lần QC không tải liên tiếp trước khi nghỉ dài (mặc định: 3)",
    )
    parser.add_argument(
        "--no-fill-long-backoff", type=float, default=300.0,
        help="thời gian nghỉ dài sau khi liên tục no-fill (giây, mặc định: 300)",
    )
    parser.add_argument(
        "--reward-wait", type=float, default=None,
        help="sau N giây không thấy QC thì coi là no-fill (mặc định theo target)",
    )
    parser.add_argument(
        "--skip-after", type=float, default=None,
        help="StoryBlast: bấm skip góc trái sau N giây trong QC (mặc định: 75)",
    )
    parser.add_argument(
        "--no-auto-chain", action="store_true",
        help="StoryBlast: tắt tự bấm Nhận thưởng khi popup Hộp quà xuất hiện",
    )
    parser.add_argument(
        "--chain-delay", type=float, default=12.0,
        help="StoryBlast: dwell ngẫu nhiên trên popup Hộp quà trước khi bấm Nhận thưởng (giây, mặc định: 12)",
    )
    parser.add_argument(
        "--chain-cooldown", type=float, default=90.0,
        help="StoryBlast: nghỉ tối thiểu giữa 2 chu trình tự nhận (giây, mặc định: 90)",
    )
    parser.add_argument(
        "--chain-stage-timeout", type=float, default=60.0,
        help="StoryBlast: bỏ qua UI dump cũ hơn N giây (mặc định: 60)",
    )
    parser.add_argument("--duration", type=float, default=0, help="chạy N giây rồi dừng (0 = vô hạn)")
    parser.add_argument(
        "--capture-xml-dir", default=None,
        help="StoryBlast: lưu mỗi UI dump thành stream_*.xml để cải thiện parser (tùy chọn)",
    )
    parser.add_argument("--snapshot", default=None, help="lưu 1 frame rồi thoát (dùng để cắt template)")
    parser.add_argument("--dry-run", action="store_true", help="chỉ log, không bấm")
    parser.add_argument(
        "--restore-focus",
        action=argparse.BooleanOptionalAction,
        default=True,
        help="khi kết thúc, đưa focus về component chỉ định (mặc định: bật)",
    )
    parser.add_argument(
        "--restore-component",
        default="ai.antigem/.MainActivity",
        help="component được focus lại sau khi bot dừng",
    )
    parser.add_argument("--debug", action="store_true")
    return parser


def _restore_focus(adb: Adb, component: str) -> None:
    try:
        adb.shell(f"am start -n {component}", timeout=15)
        package = component.split("/", 1)[0]
        focus = ""
        for _ in range(8):
            focus = adb.foreground()
            if package in focus:
                break
            time.sleep(0.5)
        if package in focus:
            print(f"[bot] focus lại: {component}")
        else:
            print(f"[bot] am start đã gọi nhưng focus chưa thấy {package}: {focus}")
    except Exception as exc:
        print(f"[bot] không focus lại được: {exc}")


def main(argv=None) -> int:
    args = build_parser().parse_args(argv)
    adb = Adb(args.serial)
    devices = adb.devices()
    if not devices:
        raise SystemExit(
            f"Không thấy thiết bị adb {adb.serial or ''} "
            f"(state={adb.state()}). Chạy `adb connect ...` trước."
        )
    if args.serial is None and len(devices) == 1:
        adb.serial = devices[0]

    templates_dir = args.templates or TARGET_TEMPLATES[args.target]
    vision = Vision(templates_dir, threshold=args.threshold, debug=args.debug)
    config = StealthConfig(debug=args.debug)
    policy = StealthPolicy(config)

    client = ScrcpyClient(
        adb,
        max_size=args.max_size,
        bit_rate=args.bitrate,
        max_fps=args.fps,
    )
    print(f"[bot] target={args.target} adb={adb.serial or devices[0]}")
    # Log tập trung: console + file.
    _original_stdout = sys.stdout
    _log_fh = open(_LOG_PATH, "a", encoding="utf-8")
    sys.stdout = _TeeText(sys.stdout, _log_fh)
    try:
        client.start()
        policy.screen = (client.width, client.height)
    except Exception:
        client.close()
        if args.restore_focus and not args.snapshot:
            _restore_focus(adb, args.restore_component)
        raise

    reward_kwargs = {} if args.reward_wait is None else {"reward_wait": args.reward_wait}
    story_kwargs = {
        "auto_chain": not args.no_auto_chain,
        "chain_delay": args.chain_delay,
        "chain_cooldown": args.chain_cooldown,
        "chain_stage_timeout": args.chain_stage_timeout,
        # Bounds UI dump là toạ độ thiết bị thật, không phải frame đã scale.
        "ui_size": (client.display_width, client.display_height),
    }
    if args.skip_after is not None:
        story_kwargs["skip_after"] = args.skip_after
    if args.target == "flickjoy":
        strategy = FlickJoyStrategy(
            vision,
            args.debug,
            claim_cooldown=args.claim_cooldown,
            no_fill_limit=args.no_fill_limit,
            no_fill_long_backoff=args.no_fill_long_backoff,
            **reward_kwargs,
        )
    elif args.target == "storyblast":
        strategy = StoryBlastStrategy(
            vision,
            args.debug,
            claim_cooldown=args.claim_cooldown,
            no_fill_limit=args.no_fill_limit,
            no_fill_long_backoff=args.no_fill_long_backoff,
            **reward_kwargs,
            **story_kwargs,
        )

    started = time.monotonic()
    saved = False
    foreground = ""
    next_fg_check = 0.0
    last_ui_seq = 0
    stream_count = 0
    last_frames = client.frames_received
    last_frame_at = time.monotonic()
    stalled = False
    ui_worker = None
    if args.target == "storyblast" and not args.snapshot:
        ui_worker = UiDumpWorker(adb)
        ui_worker.start()
    try:
        while True:
            now = time.monotonic()
            if args.duration and now - started >= args.duration:
                break
            if client.frames_received != last_frames:
                last_frames = client.frames_received
                last_frame_at = now
            elif stream_stalled(now, last_frame_at, last_frames):
                limit = STREAM_STALL_TIMEOUT if last_frames else STREAM_START_TIMEOUT
                print(
                    f"[bot] không nhận frame mới trong {limit:.0f}s "
                    f"(frames={last_frames}); thoát để không bấm trên frame cũ"
                )
                stalled = True
                break

            frame = client.latest_frame()
            if frame is None:
                time.sleep(0.05)
                continue

            if args.snapshot and not saved:
                # Frame đầu sau khi decoder khởi động thường vẫn đen; đợi frame
                # có nội dung thật để ảnh cắt template không bị hỏng.
                if float(frame.mean()) < 8 and time.monotonic() - started < 10:
                    time.sleep(0.1)
                    continue
                imwrite(args.snapshot, frame)
                print(f"[bot] đã lưu snapshot: {args.snapshot}")
                saved = True
                break

            # dumpsys window khá nặng: chỉ hỏi mỗi giây, đủ để gate theo activity.
            if time.monotonic() >= next_fg_check:
                try:
                    foreground = adb.foreground()
                    if (
                        args.target in ("flickjoy", "storyblast")
                        and PACKAGES[args.target] not in foreground
                    ):
                        visible = adb.visible_windows(PACKAGES[args.target])
                        if visible:
                            foreground += "\n" + visible
                except Exception:
                    foreground = ""
                next_fg_check = time.monotonic() + 1.0

            # UI dump chạy ở thread nền; chỉ parse khi có bản mới để không
            # lặp lại công việc mỗi frame. Dump lỗi giữ nguyên bản tốt gần nhất.
            if ui_worker is not None:
                xml, at, seq = ui_worker.latest()
                if seq != last_ui_seq:
                    last_ui_seq = seq
                    if args.capture_xml_dir and PACKAGES["storyblast"] in xml:
                        # Reuse chính dump của bot: không chạy collector
                        # external song song (sẽ giành `uiautomator dump`
                        # và sinh XML rỗng / no idle state).
                        os.makedirs(args.capture_xml_dir, exist_ok=True)
                        stream_count += 1
                        with open(
                            os.path.join(
                                args.capture_xml_dir,
                                f"stream_{stream_count:04d}_{int(time.time() * 1000)}.xml",
                            ),
                            "w", encoding="utf-8",
                        ) as fh:
                            fh.write(xml)
                    strategy.ui_state = storyblast_ui_state(
                        xml,
                        PACKAGES["storyblast"],
                        (client.display_width, client.display_height),
                    )
                    strategy.ui_state["at"] = at

            action = strategy.decide(frame, foreground)
            if action is not None:
                print(
                    f"[bot] {time.strftime('%H:%M:%S')} ACTION {action.kind} "
                    f"({action.x},{action.y}) {action.reason} stealth={action.stealth_kind} "
                    f"focus={foreground[:70]}"
                )
                if action.kind == "restart":
                    if not args.dry_run:
                        adb.force_stop(PACKAGES[args.target])
                        adb.start_app(PACKAGES[args.target])
                    strategy.note_result(action, True)
                elif action.kind == "back":
                    policy.wait_for(action.stealth_kind)
                    ok = client.back() if not args.dry_run else True
                    policy.note(action.stealth_kind, ok)
                    strategy.note_result(action, ok)
                else:
                    policy.wait_for(action.stealth_kind)
                    x, y = policy.jitter(action.x, action.y, action.w, action.h)
                    hold_ms = int(policy.hold_duration() * 1000) if not args.dry_run else 70
                    ok = client.tap(x, y, hold_ms=hold_ms) if not args.dry_run else True
                    policy.note(action.stealth_kind, ok)
                    strategy.note_result(action, ok)
                    if args.debug and ok:
                        imwrite(
                            os.path.join(os.path.dirname(args.snapshot or "debug.png"),
                                         f"debug_{int(time.time())}.png"),
                            frame,
                        )
                if args.debug:
                    st = getattr(strategy, "ui_state", None) or {}
                    print(
                        f"[bot] UI-STATE sau action: keys={sorted(st.keys())} "
                        f"speed_menu_open={st.get('speed_menu_open')} "
                        f"speed_3x={st.get('speed_3x')} "
                        f"speed_value={st.get('speed_value')} "
                        f"gift_claim={st.get('gift_claim')} "
                        f"ad_rewarded={st.get('ad_rewarded')} "
                        f"ad_skip={st.get('ad_skip')} ad_cta={st.get('ad_cta')}"
                    )

            time.sleep(args.interval)
    except KeyboardInterrupt:
        print("\n[bot] dừng bởi người dùng")
    finally:
        sys.stdout.flush()
        _log_fh.close()
        sys.stdout = _original_stdout
        if ui_worker is not None:
            ui_worker.stop()
        print(f"[bot] frames={client.frames_received}, đóng scrcpy…")
        if client.frames_received == 0:
            server_tail = " | ".join(client._server_log[-4:])
            ffmpeg_tail = " | ".join(client.ffmpeg_stderr[-4:])
            print(f"[bot] no-frame server={server_tail!r} ffmpeg={ffmpeg_tail!r}")
        client.close()
        if args.restore_focus and not args.snapshot:
            _restore_focus(adb, args.restore_component)
    return 1 if stalled else 0


if __name__ == "__main__":
    raise SystemExit(main())
