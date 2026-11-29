"""OpenCV vision: nhận nút bằng template matching + heuristic nút X, banh bằng màu."""

from __future__ import annotations

import os
from dataclasses import dataclass
from typing import Dict, List, Optional, Sequence

import cv2
import numpy as np


@dataclass
class Detection:
    kind: str
    x: int          # tâm
    y: int
    w: int
    h: int
    confidence: float

    @property
    def center(self) -> tuple[int, int]:
        return self.x, self.y


class Vision:
    SCALES = (0.7, 0.85, 1.0, 1.15, 1.3)

    def __init__(self, templates_dir: str, threshold: float = 0.82, debug: bool = False):
        self.templates_dir = templates_dir
        self.threshold = threshold
        self.debug = debug
        self.templates: Dict[str, List[np.ndarray]] = {}
        self.load_templates()

    def load_templates(self) -> None:
        self.templates.clear()
        if not os.path.isdir(self.templates_dir):
            return
        for name in sorted(os.listdir(self.templates_dir)):
            if not name.lower().endswith((".png", ".jpg", ".jpeg")):
                continue
            image = cv2.imread(os.path.join(self.templates_dir, name), cv2.IMREAD_COLOR)
            if image is not None:
                kind = os.path.splitext(name)[0].lower()
                self.templates.setdefault(kind, []).append(image)
        if self.debug:
            print(f"[vision] templates: " + ", ".join(
                f"{k}:{len(v)}" for k, v in self.templates.items()
            ) or "(rỗng)")

    def match(self, frame: np.ndarray, kind: str, threshold: Optional[float] = None) -> List[Detection]:
        """Multi-scale template matching cho một nhóm template (tên file = kind)."""
        templates = self.templates.get(kind, [])
        if not templates:
            return []
        limit = threshold if threshold is not None else self.threshold
        found: List[Detection] = []
        fh, fw = frame.shape[:2]
        for template in templates:
            th, tw = template.shape[:2]
            for scale in self.SCALES:
                sw, sh = int(tw * scale), int(th * scale)
                if sw < 8 or sh < 8 or sw > fw or sh > fh:
                    continue
                resized = cv2.resize(template, (sw, sh), interpolation=cv2.INTER_AREA)
                result = cv2.matchTemplate(frame, resized, cv2.TM_CCOEFF_NORMED)
                _, max_val, _, max_loc = cv2.minMaxLoc(result)
                if max_val >= limit:
                    found.append(
                        Detection(kind, max_loc[0] + sw // 2, max_loc[1] + sh // 2, sw, sh, float(max_val))
                    )
        return self._nms(found)

    @staticmethod
    def _nms(detections: Sequence[Detection]) -> List[Detection]:
        result: List[Detection] = []
        for item in sorted(detections, key=lambda d: d.confidence, reverse=True):
            duplicate = False
            for other in result:
                if abs(item.x - other.x) < max(item.w, other.w) * 0.5 and \
                   abs(item.y - other.y) < max(item.h, other.h) * 0.5:
                    duplicate = True
                    break
            if not duplicate:
                result.append(item)
        return result

    def detect_close_heuristic(self, frame: np.ndarray) -> List[Detection]:
        """Fallback: tìm nút tròn nhỏ có nét chéo (X) bằng Hough + độ sáng đường chéo."""
        gray = cv2.cvtColor(frame, cv2.COLOR_BGR2GRAY)
        circles = cv2.HoughCircles(
            gray, cv2.HOUGH_GRADIENT, dp=1.2, minDist=40,
            param1=90, param2=18, minRadius=10, maxRadius=42
        )
        result: List[Detection] = []
        if circles is None:
            return result
        for x, y, r in np.round(circles[0]).astype(int):
            # Chỉ xét nút gần góc trên/cạnh (vị trí close thường ở đó).
            h, w = gray.shape[:2]
            if not (x < w * 0.18 or x > w * 0.82) or y > h * 0.35:
                continue
            patch = gray[max(0, y - r):y + r, max(0, x - r):x + r]
            if patch.size < 16:
                continue
            diag = np.concatenate([
                np.diag(patch), np.diag(np.fliplr(patch))
            ]).mean()
            rest = patch.mean()
            if diag > rest * 1.25 and rest < 200:
                result.append(Detection("close_heuristic", int(x), int(y), int(r * 2), int(r * 2), 0.7))
        return result

    def detect_balls(self, frame: np.ndarray) -> List[tuple[int, int]]:
        """Banh màu vàng kim / xanh ngọc (theo logic game gốc)."""
        hsv = cv2.cvtColor(frame, cv2.COLOR_BGR2HSV)
        gold = cv2.inRange(hsv, (18, 110, 140), (38, 255, 255))
        teal = cv2.inRange(hsv, (75, 90, 100), (105, 255, 255))
        mask = cv2.bitwise_or(gold, teal)
        kernel = cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (9, 9))
        mask = cv2.morphologyEx(mask, cv2.MORPH_OPEN, kernel)
        mask = cv2.morphologyEx(mask, cv2.MORPH_CLOSE, kernel)
        contours, _ = cv2.findContours(mask, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
        centers = []
        for contour in contours:
            area = cv2.contourArea(contour)
            if area < 180 or area > 12_000:
                continue
            (cx, cy), radius = cv2.minEnclosingCircle(contour)
            if radius < 8:
                continue
            circularity = 4 * np.pi * area / max(1, cv2.arcLength(contour, True) ** 2)
            if circularity < 0.55:
                continue
            centers.append((int(cx), int(cy)))
        return centers

    def find_any(self, frame: np.ndarray, kinds: Sequence[str], threshold: Optional[float] = None) -> List[Detection]:
        result: List[Detection] = []
        for kind in kinds:
            result.extend(self.match(frame, kind, threshold))
        return self._nms(result)
