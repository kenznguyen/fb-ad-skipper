"""Parse UI dump XML → state dict cho StoryBlast."""

from __future__ import annotations

import re
import xml.etree.ElementTree as ET
from typing import Tuple

REFERENCE_UI_W = 1080
REFERENCE_UI_H = 2400

CLOSE_CORNER_MIN_X = 900
CLOSE_CORNER_MAX_Y = 260
CLOSE_CORNER_MIN_SIZE = 20

CTA_TEXT_KEYS = ("install", "download", "tải về", "cài đặt")
REWARD_TEXT_KEYS = ("you have been rewarded", "you are rewarded", "nhận thưởng thành công", "đã nhận thưởng")
SKIP_LABEL_KEYS = (
    "closebutton", "close_button", "mbridge_rl_playing_close", "mbridge_close",
    "playable-skip", "playable_close", "playable-close", "m-playable-close",
    "skip", "đóng", "bỏ qua",
)


def _bounds_box(value: str) -> Tuple[int, int, int, int] | None:
    match = re.search(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", value)
    if not match:
        return None
    left, top, right, bottom = (int(p) for p in match.groups())
    if right <= left or bottom <= top:
        return None
    return ((left + right) // 2, (top + bottom) // 2, right - left, bottom - top)


def _is_close_corner(box, ui_size=(REFERENCE_UI_W, REFERENCE_UI_H)):
    ui_w, ui_h = ui_size
    x, y, w, h = box
    min_size = max(8, int(CLOSE_CORNER_MIN_SIZE * ui_w / REFERENCE_UI_W))
    return (
        x >= int(CLOSE_CORNER_MIN_X * ui_w / REFERENCE_UI_W)
        and y <= int(CLOSE_CORNER_MAX_Y * ui_h / REFERENCE_UI_H)
        and w >= min_size
        and h >= min_size
    )


def storyblast_ui_state(xml: str, expected_package: str = "", ui_size=(REFERENCE_UI_W, REFERENCE_UI_H)):
    state = {
        "clip_tab_ok": False,
        "timer_popup": False,
        "gift_claim": None,
        "ad_rewarded": False,
        "ad_skip": None,
        "speed_value": None,
        "speed_settings": None,
        "speed_menu_open": False,
        "speed_3x": None,
        "ad_cta": None,
    }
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
    speed_texts = []
    cta_candidates = []
    skip_candidates = []
    corner_candidates = []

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
        if any(key in label for key in REWARD_TEXT_KEYS) and "left to be rewarded" not in label:
            state["ad_rewarded"] = True
        box = _bounds_box(node.get("bounds", ""))
        source = {
            "text": text,
            "desc": desc,
            "rid": rid,
            "bounds": node.get("bounds", ""),
            "clickable": node.get("clickable", ""),
        }
        if (
            box
            and "tốc độ" not in label
            and any(key in label for key in CTA_TEXT_KEYS)
            and box[0] > 200
            and box[1] > 300
        ):
            cta_candidates.append((box, source))
        if box and _is_close_corner(box, ui_size) and any(key in label for key in SKIP_LABEL_KEYS):
            priority = 0 if node.get("clickable") == "true" else 1
            skip_candidates.append((priority, box, source))
        if (
            not skip_candidates
            and node.get("clickable") == "true"
            and box
            and _is_close_corner(box, ui_size)
        ):
            corner_candidates.append((box, source))

    if speed_label_node is not None:
        label_box = _bounds_box(speed_label_node.get("bounds", ""))
        if label_box:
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
        cta_candidates.sort(key=lambda item: -(item[0][2] * item[0][3]))
        state["ad_cta"] = cta_candidates[0][0]
        state["ad_cta_source"] = cta_candidates[0][1]
    if skip_candidates:
        skip_candidates.sort(key=lambda item: item[0])
        state["ad_skip"] = skip_candidates[0][1]
        state["ad_skip_source"] = skip_candidates[0][2]
    elif state["ad_rewarded"] and corner_candidates:
        corner_candidates.sort(key=lambda item: (-item[0][0], item[0][1]))
        state["ad_skip"] = corner_candidates[0][0]
        state["ad_skip_source"] = corner_candidates[0][1]
    return state