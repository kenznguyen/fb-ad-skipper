"""CLI bot StoryBlast dùng Shizuku."""

from __future__ import annotations

import argparse
import os
import sys
import threading
import time

from .rish_control import ShizukuControl
from .strategy import StoryBlastStrategy
from .stealth import StealthConfig, StealthPolicy
from .ui_parser import storyblast_ui_state, REFERENCE_UI_W, REFERENCE_UI_H

PACKAGES = {"storyblast": "com.story.blast.video.play"}
UI_DUMP_PATH = "/sdcard/stealth_sb_ui.xml"
UI_DUMP_TIMEOUT = 45
UI_DUMP_INTERVAL = 0.5
LOG_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)), "storyblast_shizuku.log")


class _TeeText:
    def __init__(self, *streams):
        self.streams = streams

    def write(self, text: str) -> int:
        count = 0
        for stream in self.streams:
            try:
                count += stream.write(text)
            except Exception:
                pass
        return count

    def flush(self) -> None:
        for stream in self.streams:
            try:
                stream.flush()
            except Exception:
                pass


class UiDumpWorker:
    def __init__(self, control: ShizukuControl, timeout: int = UI_DUMP_TIMEOUT, interval: float = UI_DUMP_INTERVAL):
        self.control = control
        self.timeout = timeout
        self.interval = interval
        self._stop = threading.Event()
        self._lock = threading.Lock()
        self._xml = ""
        self._at = 0.0
        self._seq = 0
        self._thread = None

    def start(self):
        self._thread = threading.Thread(target=self._run, daemon=True)
        self._thread.start()

    def stop(self):
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=1.0)

    def _run(self):
        while not self._stop.is_set():
            try:
                xml = self.control.dump_ui(UI_DUMP_PATH)
            except Exception:
                xml = ""
            if xml.strip().startswith("<"):
                with self._lock:
                    self._xml = xml
                    self._at = time.monotonic()
                    self._seq += 1
            self._stop.wait(self.interval)

    def latest(self):
        with self._lock:
            return self._xml, self._at, self._seq


def build_parser():
    parser = argparse.ArgumentParser(description="StoryBlast bot via Shizuku")
    parser.add_argument("--serial", default=None, help="ignored, for compat")
    parser.add_argument("--duration", type=float, default=0, help="chạy N giây rồi dừng (0 = vô hạn)")
    parser.add_argument("--dry-run", action="store_true", help="chỉ log, không bấm")
    parser.add_argument("--debug", action="store_true")
    parser.add_argument("--auto-chain", action="store_true", default=True)
    parser.add_argument("--no-auto-chain", action="store_true")
    parser.add_argument("--chain-delay", type=float, default=12.0)
    parser.add_argument("--chain-cooldown", type=float, default=90.0)
    parser.add_argument("--chain-stage-timeout", type=float, default=60.0)
    parser.add_argument("--skip-after", type=float, default=None)
    parser.add_argument("--reward-wait", type=float, default=None)
    parser.add_argument("--claim-cooldown", type=float, default=90.0)
    parser.add_argument("--no-fill-limit", type=int, default=3)
    parser.add_argument("--no-fill-long-backoff", type=float, default=300.0)
    parser.add_argument("--restore-focus", action=argparse.BooleanOptionalAction, default=True)
    parser.add_argument("--restore-component", default="ai.antigem/.MainActivity")
    return parser


def _restore_focus(control, component):
    try:
        control.start_app(component.split("/")[0])
        print(f"[bot] focus lại: {component}")
    except Exception as exc:
        print(f"[bot] không focus lại được: {exc}")


def main(argv=None) -> int:
    args = build_parser().parse_args(argv)
    original_stdout = sys.stdout
    log_fh = open(LOG_PATH, "a", encoding="utf-8")
    sys.stdout = _TeeText(sys.stdout, log_fh)
    try:
        return _run(args)
    finally:
        sys.stdout.flush()
        log_fh.close()
        sys.stdout = original_stdout


def _run(args) -> int:
    control = ShizukuControl(debug=args.debug)
    w, h = control.display_size()
    print(f"[bot] display={w}x{h}")
    print(f"[bot] log={LOG_PATH}")

    config = StealthConfig(debug=args.debug)
    policy = StealthPolicy(config)
    policy.screen = (w, h)

    ui_size = (w, h)
    story_kwargs = {
        "auto_chain": not args.no_auto_chain,
        "chain_delay": args.chain_delay,
        "chain_cooldown": args.chain_cooldown,
        "chain_stage_timeout": args.chain_stage_timeout,
        "ui_size": ui_size,
        "claim_cooldown": args.claim_cooldown,
        "no_fill_limit": args.no_fill_limit,
        "no_fill_long_backoff": args.no_fill_long_backoff,
    }
    if args.skip_after is not None:
        story_kwargs["skip_after"] = args.skip_after
    if args.reward_wait is not None:
        story_kwargs["reward_wait"] = args.reward_wait

    strategy = StoryBlastStrategy(debug=args.debug, **story_kwargs)

    ui_worker = UiDumpWorker(control)
    ui_worker.start()

    started = time.monotonic()
    last_ui_seq = 0
    foreground = ""
    next_fg_check = 0.0
    last_xml = ""

    try:
        while True:
            now = time.monotonic()
            if args.duration and now - started >= args.duration:
                break

            if time.monotonic() >= next_fg_check:
                try:
                    foreground = control.foreground()
                    pkg = PACKAGES["storyblast"]
                    if pkg not in foreground:
                        visible = control.visible_windows(pkg)
                        if visible:
                            foreground += "\n" + visible
                except Exception:
                    foreground = ""
                next_fg_check = time.monotonic() + 1.0

            xml, at, seq = ui_worker.latest()
            if seq != last_ui_seq:
                last_ui_seq = seq
                last_xml = xml
                strategy.ui_state = storyblast_ui_state(xml, PACKAGES["storyblast"], ui_size)
                strategy.ui_state["at"] = at

            action = strategy.decide(foreground)
            if action is not None:
                st = getattr(strategy, "ui_state", {}) or {}
                source = ""
                if action.reason in ("skip_after_reward", "close_after_store"):
                    src = st.get("ad_skip_source") or {}
                    if src:
                        source = f" src={src.get('desc') or src.get('text') or src.get('rid') or ''!r} bounds={src.get('bounds','')}"
                elif action.reason == "playable_cta":
                    src = st.get("ad_cta_source") or {}
                    if src:
                        source = f" src={src.get('text') or src.get('desc') or src.get('rid') or ''!r} bounds={src.get('bounds','')}"
                elif action.reason == "gift_claim":
                    source = f" bounds=[{action.x - action.w//2},{action.y - action.h//2}][{action.x + action.w//2},{action.y + action.h//2}]"

                print(
                    f"[bot] {time.strftime('%H:%M:%S')} ACTION {action.kind} "
                    f"({action.x},{action.y}) wh=({action.w},{action.h}) "
                    f"{action.reason} stealth={action.stealth_kind}{source}"
                )

                if action.reason in ("skip_after_reward", "close_after_store", "playable_cta", "gift_claim"):
                    dump_dir = os.path.join(os.path.dirname(LOG_PATH), "dumps")
                    os.makedirs(dump_dir, exist_ok=True)
                    ts = int(time.time() * 1000)
                    name = f"{ts}_{action.reason}.xml"
                    try:
                        with open(os.path.join(dump_dir, name), "w", encoding="utf-8") as fh:
                            fh.write(last_xml or "")
                        print(f"[bot] dump={os.path.join(dump_dir, name)}")
                    except Exception as exc:
                        print(f"[bot] không lưu dump: {exc}")

                if action.kind == "restart":
                    if not args.dry_run:
                        control.force_stop(PACKAGES["storyblast"])
                        control.start_app(PACKAGES["storyblast"])
                    strategy.note_result(action, True)
                elif action.kind == "back":
                    policy.wait_for(action.stealth_kind)
                    ok = control.back() if not args.dry_run else True
                    policy.note(action.stealth_kind, ok)
                    strategy.note_result(action, ok)
                else:
                    policy.wait_for(action.stealth_kind)
                    x, y = policy.jitter(action.x, action.y, action.w, action.h)
                    hold = policy.hold_duration()
                    if not args.dry_run:
                        time.sleep(hold)
                        ok = control.tap(x, y)
                    else:
                        ok = True
                    policy.note(action.stealth_kind, ok)
                    strategy.note_result(action, ok)

            time.sleep(0.2)
    except KeyboardInterrupt:
        print("\n[bot] dừng bởi người dùng")
    finally:
        ui_worker.stop()
        if args.restore_focus and not args.dry_run:
            _restore_focus(control, args.restore_component)
    return 0