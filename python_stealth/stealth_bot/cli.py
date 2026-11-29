"""CLI: python -m stealth_bot --target flickjoy|game"""

from __future__ import annotations

import argparse
import os
import time

import cv2

from .adb import Adb
from .scrcpy import ScrcpyClient
from .stealth import StealthConfig, StealthPolicy
from .strategies import FlickJoyStrategy, GameStrategy
from .vision import Vision

PACKAGES = {
    "flickjoy": "com.popreels.dramas",
    "game": "com.popreels.dramas",  # đổi nếu game dùng package khác
}


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Stealth bot: scrcpy + OpenCV, không dùng Accessibility")
    parser.add_argument("--target", choices=("flickjoy", "game"), default="flickjoy")
    parser.add_argument("--serial", default=None, help="adb serial, ví dụ localhost:39771")
    parser.add_argument("--templates", default="templates", help="thư mục ảnh mẫu (tên file = kind)")
    parser.add_argument("--threshold", type=float, default=0.82)
    parser.add_argument("--max-size", type=int, default=960)
    parser.add_argument("--bitrate", type=int, default=2_000_000)
    parser.add_argument("--fps", type=int, default=24)
    parser.add_argument("--interval", type=float, default=0.08, help="chu kỳ quét frame (giây)")
    parser.add_argument("--duration", type=float, default=0, help="chạy N giây rồi dừng (0 = vô hạn)")
    parser.add_argument("--snapshot", default=None, help="lưu 1 frame rồi thoát (dùng để cắt template)")
    parser.add_argument("--dry-run", action="store_true", help="chỉ log, không bấm")
    parser.add_argument("--debug", action="store_true")
    return parser


def main(argv=None) -> int:
    args = build_parser().parse_args(argv)
    adb = Adb(args.serial)
    devices = adb.devices()
    if not devices:
        raise SystemExit("Không thấy thiết bị adb. Chạy `adb connect ...` trước.")
    if args.serial is None and len(devices) == 1:
        adb.serial = devices[0]

    vision = Vision(args.templates, threshold=args.threshold, debug=args.debug)
    config = StealthConfig(debug=args.debug)
    policy = StealthPolicy(config)

    client = ScrcpyClient(
        adb,
        max_size=args.max_size,
        bit_rate=args.bitrate,
        max_fps=args.fps,
    )
    print(f"[bot] target={args.target} adb={adb.serial or devices[0]}")
    client.start()
    policy.screen = (client.width, client.height)

    strategy = (
        FlickJoyStrategy(vision, args.debug)
        if args.target == "flickjoy"
        else GameStrategy(vision, args.debug)
    )

    started = time.monotonic()
    saved = False
    try:
        while True:
            frame = client.latest_frame()
            if frame is None:
                time.sleep(0.05)
                continue

            if args.snapshot and not saved:
                cv2.imwrite(args.snapshot, frame)
                print(f"[bot] đã lưu snapshot: {args.snapshot}")
                saved = True
                break

            action = strategy.decide(frame)
            if action is not None:
                print(
                    f"[bot] {time.strftime('%H:%M:%S')} {action.kind} "
                    f"({action.x},{action.y}) {action.reason}"
                )
                if action.kind == "restart":
                    if not args.dry_run:
                        adb.force_stop(PACKAGES[args.target])
                        adb.start_app(PACKAGES[args.target])
                    strategy.note_result(action, True)
                else:
                    policy.wait_for(action.stealth_kind)
                    x, y = policy.jitter(action.x, action.y)
                    if not args.dry_run:
                        client.tap(x, y)
                    policy.note(action.stealth_kind)
                    strategy.note_result(action, True)
                    if args.debug:
                        cv2.imwrite(
                            os.path.join(os.path.dirname(args.snapshot or "debug.png"),
                                         f"debug_{int(time.time())}.png"),
                            frame,
                        )

            if args.duration and time.monotonic() - started >= args.duration:
                break
            time.sleep(args.interval)
    except KeyboardInterrupt:
        print("\n[bot] dừng bởi người dùng")
    finally:
        print(f"[bot] frames={client.frames_received}, đóng scrcpy…")
        client.close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
