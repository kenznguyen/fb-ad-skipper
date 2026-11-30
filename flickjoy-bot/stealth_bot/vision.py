"""Nhận diện ảnh bằng NumPy + Pillow (không cần cv2 trên Android/Python 3.14).

API giữ nguyên để strategies.py không đổi: match(), detect_close_heuristic(),
detect_balls(). Ảnh trả về/se đưa vào đều là BGR numpy uint8,
khớp định dạng khung hình ffmpeg rawvideo bgr24.
"""

from __future__ import annotations

import os
import re
from collections import deque
from dataclasses import dataclass
from typing import Dict, Iterable, List, Optional, Sequence, Tuple

import numpy as np
from PIL import Image, ImageDraw

Array = np.ndarray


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


def _gray(image: Array) -> Array:
    if image.ndim == 2:
        return image.astype(np.float32)
    # BGR -> luma (weight theo BT.601 nhưng đảo thứ tự kênh).
    return (
        image[..., 2].astype(np.float32) * 0.299
        + image[..., 1].astype(np.float32) * 0.587
        + image[..., 0].astype(np.float32) * 0.114
    )


def _integral(image: Array) -> Array:
    # float32 mất chính xác khi trừ sum_i2 - sum_i^2/n trên frame lớn,
    # làm variance âm/mẫu số quá nhỏ và NCC vượt 1.
    padded = np.pad(image.astype(np.float64), ((1, 0), (1, 0)), mode="constant")
    return padded.cumsum(axis=0).cumsum(axis=1)


def _window_sums(integral: Array, h: int, w: int) -> Array:
    return (
        integral[h:, w:]
        - integral[:-h, w:]
        - integral[h:, :-w]
        + integral[:-h, :-w]
    )


def _ncc(
    frame: Array,
    template: Array,
    frame_fft: Optional[Array] = None,
    frame_integral: Optional[Array] = None,
    frame_sq_integral: Optional[Array] = None,
    fft_shape: Optional[Tuple[int, int]] = None,
) -> Array:
    """Normalized cross-correlation cho mọi vị trí template nằm trong frame.

    FFT/integral của frame được truyền vào từ Vision.match() để dùng lại cho
    mọi template/scale trong cùng một frame (giảm đáng kể CPU).
    """
    h, w = template.shape
    fh, fw = frame.shape
    if h > fh or w > fw:
        return np.zeros((1, 1), dtype=np.float32)

    fi = frame_integral if frame_integral is not None else _integral(frame)
    ti = _integral(template)
    sum_i = _window_sums(fi, h, w)
    sq = frame_sq_integral if frame_sq_integral is not None else _integral(frame * frame)
    sum_i2 = _window_sums(sq, h, w)

    sum_t = float(ti[-1, -1])
    sum_t2 = float(_integral(template * template)[-1, -1])
    count = float(h * w)
    mean_t = sum_t / count
    var_t = sum_t2 - sum_t * sum_t / count
    if var_t <= 1e-6:
        return np.zeros((fh - h + 1, fw - w + 1), dtype=np.float32)

    # Tương quan chéo bằng FFT. Kích thước FFT phải >= fh+h-1, fw+w-1 nếu
    # không kết quả bị quấn vòng (wrap-around) và confidence có thể vượt 1.
    if fft_shape is None:
        fft_shape = (fh + h - 1, fw + w - 1)
    if frame_fft is None:
        frame_fft = np.fft.rfft2(frame, s=fft_shape)
    # frame_fft được tính cho template lớn nhất; template nhỏ hơn phải đệm
    # lên cùng fft_shape mới nhân được với nhau.
    corr = np.fft.irfft2(
        frame_fft * np.conj(np.fft.rfft2(template, s=fft_shape)),
        s=fft_shape,
    )[: fh - h + 1, : fw - w + 1].astype(np.float64)

    numerator = corr - sum_i * mean_t
    var_i = np.maximum(sum_i2 - sum_i * sum_i / count, 0.0)
    denom = np.sqrt(var_i * var_t)
    result = np.divide(numerator, denom, out=np.zeros_like(numerator), where=denom > 1e-6)
    # NCC đúng luôn nằm trong [-1, 1]; clamp để chặn sai số FFT/integral.
    return np.clip(result, -1.0, 1.0).astype(np.float32)


def _erode(mask: Array) -> Array:
    out = mask.copy()
    for dy, dx in ((1, 0), (-1, 0), (0, 1), (0, -1)):
        shifted = np.roll(mask, (dy, dx), axis=(0, 1))
        if dy > 0:
            shifted[:dy, :] = False
        elif dy < 0:
            shifted[dy:, :] = False
        if dx > 0:
            shifted[:, :dx] = False
        elif dx < 0:
            shifted[:, dx:] = False
        out &= shifted
    return out


def _dilate(mask: Array) -> Array:
    out = mask.copy()
    for dy, dx in ((1, 0), (-1, 0), (0, 1), (0, -1)):
        shifted = np.roll(mask, (dy, dx), axis=(0, 1))
        if dy > 0:
            shifted[:dy, :] = False
        elif dy < 0:
            shifted[dy:, :] = False
        if dx > 0:
            shifted[:, :dx] = False
        elif dx < 0:
            shifted[:, dx:] = False
        out |= shifted
    return out


def _components(mask: Array) -> Iterable[Tuple[int, int, int, int, int]]:
    """Trả về (min_x, min_y, max_x, max_y, area) cho mỗi vùng connected."""
    h, w = mask.shape
    visited = np.zeros_like(mask, dtype=bool)
    ys, xs = np.nonzero(mask)
    for start_y, start_x in zip(ys.tolist(), xs.tolist()):
        if visited[start_y, start_x]:
            continue
        queue: deque[tuple[int, int]] = deque([(start_y, start_x)])
        visited[start_y, start_x] = True
        min_x = max_x = start_x
        min_y = max_y = start_y
        area = 0
        while queue:
            y, x = queue.popleft()
            area += 1
            min_x, max_x = min(min_x, x), max(max_x, x)
            min_y, max_y = min(min_y, y), max(max_y, y)
            for ny, nx in ((y - 1, x), (y + 1, x), (y, x - 1), (y, x + 1)):
                if 0 <= ny < h and 0 <= nx < w and mask[ny, nx] and not visited[ny, nx]:
                    visited[ny, nx] = True
                    queue.append((ny, nx))
        yield min_x, min_y, max_x, max_y, area


class _PreparedFrame:
    """Gray/integral/FFT dùng chung cho mọi lần match() trên cùng một frame."""

    def __init__(self, frame: Array):
        self.frame = frame
        self.gray = _gray(frame)
        self.integral = _integral(self.gray)
        self.sq_integral = _integral(self.gray * self.gray)
        self._fft: Dict[Tuple[int, int], Array] = {}

    def fft(self, shape: Tuple[int, int]) -> Array:
        cached = self._fft.get(shape)
        if cached is None:
            cached = np.fft.rfft2(self.gray, s=shape)
            self._fft[shape] = cached
        return cached


def _synthetic_close() -> Array:
    """Tạo mẫu nút X tròn để fallback khi chưa có template thật."""
    size = 64
    image = Image.new("RGB", (size, size), (0, 0, 0))
    draw = ImageDraw.Draw(image)
    draw.ellipse((5, 5, size - 6, size - 6), fill=(26, 26, 30), outline=(210, 210, 215), width=3)
    draw.line((19, 19, size - 20, size - 20), fill=(235, 235, 240), width=5)
    draw.line((size - 20, 19, 19, size - 20), fill=(235, 235, 240), width=5)
    rgb = np.asarray(image, dtype=np.uint8)
    return rgb[..., ::-1].copy()  # RGB -> BGR


class Vision:
    SCALES = (0.7, 0.85, 1.0, 1.15, 1.3)

    def __init__(self, templates_dir: str, threshold: float = 0.82, debug: bool = False):
        self.templates_dir = templates_dir
        self.threshold = threshold
        self.debug = debug
        self.templates: Dict[str, List[Array]] = {}
        self._prepared: Optional[_PreparedFrame] = None
        self.load_templates()

    def load_templates(self) -> None:
        self.templates.clear()
        if os.path.isdir(self.templates_dir):
            for name in sorted(os.listdir(self.templates_dir)):
                if not name.lower().endswith((".png", ".jpg", ".jpeg")):
                    continue
                try:
                    pil = Image.open(os.path.join(self.templates_dir, name)).convert("RGB")
                except OSError:
                    continue
                rgb = np.asarray(pil, dtype=np.uint8)
                # close_1.png / close_02.png đều thuộc nhóm "close".
                kind = re.sub(r"_\d+$", "", os.path.splitext(name)[0].lower())
                self.templates.setdefault(kind, []).append(rgb[..., ::-1].copy())
        # Mẫu tổng hợp cho heuristic nút đóng.
        self.templates.setdefault("close_heuristic", []).append(_synthetic_close())
        if self.debug:
            summary = ", ".join(f"{k}:{len(v)}" for k, v in self.templates.items())
            print(f"[vision] templates: {summary or '(rỗng)'}")

    def prepare(self, frame: Array) -> _PreparedFrame:
        """Tính gray/integral một lần cho frame hiện tại.

        Strategy gọi match() 4–5 lần trên cùng frame; mỗi lần trước đây đều
        tính lại gray + hai integral float64 + FFT. Cache theo identity của
        frame để các lần gọi trong một tick dùng chung.
        """
        prepared = self._prepared
        if prepared is None or prepared.frame is not frame:
            prepared = _PreparedFrame(frame)
            self._prepared = prepared
        return prepared

    def match(
        self, frame: Array, kind: str, threshold: Optional[float] = None
    ) -> List[Detection]:
        """Multi-scale template matching cho một nhóm template (tên file = kind)."""
        templates = self.templates.get(kind, [])
        if not templates:
            return []
        limit = threshold if threshold is not None else self.threshold
        prepared = self.prepare(frame)
        gray = prepared.gray
        fh, fw = gray.shape
        # Tính một lần cho mọi template/scale trong frame này. Kích thước FFT
        # phải đủ lớn cho template lớn nhất để tránh quấn vòng tương quan.
        scaled = [
            (int(t.shape[0] * s), int(t.shape[1] * s))
            for t in templates
            for s in self.SCALES
        ]
        scaled = [(th, tw) for th, tw in scaled if 8 <= th <= fh and 8 <= tw <= fw]
        if not scaled:
            return []
        fft_shape = (
            fh + max(th for th, _ in scaled) - 1,
            fw + max(tw for _, tw in scaled) - 1,
        )
        frame_fft = prepared.fft(fft_shape)
        found: List[Detection] = []
        for template_bgr in templates:
            template = _gray(template_bgr)
            th, tw = template.shape
            for scale in self.SCALES:
                sw, sh = int(tw * scale), int(th * scale)
                if sw < 8 or sh < 8 or sw > fw or sh > fh:
                    continue
                resized = np.asarray(
                    Image.fromarray(template.astype(np.uint8)).resize((sw, sh), Image.Resampling.BILINEAR),
                    dtype=np.float32,
                )
                scores = _ncc(
                    gray, resized, frame_fft, prepared.integral,
                    prepared.sq_integral, fft_shape=fft_shape,
                )
                flat = int(np.argmax(scores))
                max_val = float(scores.flat[flat])
                if max_val >= limit:
                    y, x = np.unravel_index(flat, scores.shape)
                    found.append(
                        Detection(kind, x + sw // 2, y + sh // 2, sw, sh, max_val)
                    )
        return self._nms(found)

    @staticmethod
    def _nms(detections: Sequence[Detection]) -> List[Detection]:
        result: List[Detection] = []
        for item in sorted(detections, key=lambda d: d.confidence, reverse=True):
            duplicate = False
            for other in result:
                if (
                    abs(item.x - other.x) < max(item.w, other.w) * 0.5
                    and abs(item.y - other.y) < max(item.h, other.h) * 0.5
                ):
                    duplicate = True
                    break
            if not duplicate:
                result.append(item)
        return result

    def detect_close_heuristic(self, frame: Array) -> List[Detection]:
        """Fallback: mẫu X tròn tổng hợp, ưu tiên vùng góc trên của màn hình."""
        detections = self.match(frame, "close_heuristic", threshold=0.72)
        h, w = frame.shape[:2]
        return [
            d for d in detections
            if (d.x < w * 0.18 or d.x > w * 0.82) and d.y < h * 0.35
        ]

    def detect_balls(self, frame: Array) -> List[tuple[int, int]]:
        """Banh màu vàng kim / xanh ngọc (theo logic game gốc)."""
        b, g, r = (
            frame[..., 0].astype(np.int16),
            frame[..., 1].astype(np.int16),
            frame[..., 2].astype(np.int16),
        )
        mx = np.maximum(np.maximum(r, g), b)
        mn = np.minimum(np.minimum(r, g), b)
        diff = np.maximum(mx - mn, 1)
        # int16 * 255 tràn khi diff > 128 (32767/255) → sat âm, mất banh sáng.
        sat = (diff.astype(np.int32) * 255) // np.maximum(mx.astype(np.int32), 1)

        hue = np.zeros(frame.shape[:2], dtype=np.int16)
        is_r = mx == r
        is_g = mx == g
        hue[is_r] = ((60 * (g[is_r] - b[is_r])) // diff[is_r]) % 360
        hue[is_g] = (60 * (b[is_g] - r[is_g])) // diff[is_g] + 120
        not_rg = ~(is_r | is_g)
        hue[not_rg] = (60 * (r[not_rg] - g[not_rg])) // diff[not_rg] + 240

        gold = (hue >= 18) & (hue <= 38) & (sat >= 110) & (mx >= 140)
        teal = (hue >= 75) & (hue <= 105) & (sat >= 90) & (mx >= 100)
        mask = gold | teal
        for _ in range(2):
            mask = _erode(mask)
        for _ in range(2):
            mask = _dilate(mask)

        centers: List[tuple[int, int]] = []
        for min_x, min_y, max_x, max_y, area in _components(mask):
            if area < 180 or area > 12_000:
                continue
            bw, bh = max_x - min_x + 1, max_y - min_y + 1
            if bw < 12 or bh < 12:
                continue
            fill = area / float(bw * bh)
            if fill < 0.55 or fill > 1.15:
                continue
            aspect = bw / max(1, bh)
            if not (0.6 <= aspect <= 1.6):
                continue
            centers.append(((min_x + max_x) // 2, (min_y + max_y) // 2))
        return centers

def imwrite(path: str, frame: Array) -> None:
    """Thay cv2.imwrite(): frame BGR -> file ảnh."""
    if frame.ndim == 3 and frame.shape[2] == 3:
        rgb = frame[..., ::-1]
    else:
        rgb = frame
    Image.fromarray(np.asarray(rgb, dtype=np.uint8)).save(path)
