"""Kiểm tra nhanh logic Python, không cần thiết bị hay adb.

Chạy: python3 python_stealth/selftest.py
"""

from __future__ import annotations

import os
import random
import tempfile

import numpy as np
from PIL import Image

from stealth_bot.adb import Adb
from stealth_bot.scrcpy import _scaled_size
from stealth_bot.stealth import StealthConfig, StealthPolicy
from stealth_bot.vision import Vision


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


def check_display_size_parse() -> None:
    assert Adb.parse_display_size("Physical size: 1080x2400") == (1080, 2400)
    assert Adb.parse_display_size(
        "Physical size: 1080x2400\nOverride size: 720x1600"
    ) == (720, 1600)
    assert Adb.parse_display_size("") == (1080, 2400)
    print("✓ parse wm size ưu tiên Override size")


def check_scaled_size() -> None:
    assert _scaled_size(1080, 2400, 480) == (480, 1066)
    assert _scaled_size(1080, 2400, 960) == (960, 2132)
    print("✓ scaled size chẵn, khớp ffmpeg rawvideo")


def main() -> int:
    check_template_groups()
    check_ncc()
    check_size_aware_jitter()
    check_display_size_parse()
    check_scaled_size()
    print("Tất cả self-test OK")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
