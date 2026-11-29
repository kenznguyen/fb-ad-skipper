# Stealth bot: scrcpy + Python/OpenCV

Bot Python thuần: lấy màn hình qua **scrcpy**, nhận diện kiểu OpenCV bằng **NumPy + Pillow** (tương thích Android/Python 3.14, nơi không có wheel cv2), bấm qua **scrcpy control socket**. **Không dùng Accessibility Service**, không cần cài app skipper trên máy (chỉ cần adb).

## Cài đặt

```bash
# Android / Termux (môi trường hiện tại)
apt install python-numpy python-pillow ffmpeg

# Desktop
pip install -r requirements.txt
```

Lần đầu chạy, bot tự tải `scrcpy-server v5.0.1` từ GitHub về `~/.cache/stealth_bot/` và push vào `/data/local/tmp/stealth-scrcpy-server.jar`.

## Dùng nhanh

```bash
# Xem thử một frame để cắt template
python -m stealth_bot --target flickjoy --serial localhost:39771 --snapshot frame.png

# Chạy bot (dry-run: chỉ log, không bấm)
python -m stealth_bot --target flickjoy --serial localhost:39771 --dry-run --debug

# Chạy thật, 10 phút
python -m stealth_bot --target flickjoy --serial localhost:39771 --duration 600
```

Chạy từ thư mục `python_stealth/` (hoặc đặt `PYTHONPATH` tới thư mục này).

## Template nhận diện

Bot đọc ảnh trong `--templates` (mặc định `templates/`). **Tên file (không đuôi) là loại nút**:

| Tên file | Ý nghĩa |
|----------|---------|
| `close.png` | nút X/đóng quảng cáo |
| `double.png` | nút `NHÂN ĐÔI` |
| `less.png` | nút `Nhận ít hơn` |
| `claim.png` | nút `Nhận` / nhận thưởng ngày |
| `reward.png` | nút nhận thưởng trong game |

Cắt vùng nút từ `frame.png` ở trên, lưu vào `templates/`. Có thể có nhiều ảnh cho cùng một loại (`close_1.png`, `close_2.png`, …). Ngoài template, bot còn có heuristic tìm nút X tròn ở góc màn hình và phát hiện banh vàng/xanh ngọc bằng HSV (cho module game).

## Cơ chế Stealth (độc lập với nhận diện)

- `stealth.py`: nhịp ngẫu nhiên theo từng loại hành động (`tap` 140–380ms, `claim` 1.8–4.5s, **`ad` tối thiểu 35s**), jitter toạ độ ±8px, đôi khi "do dự" 0.7–2.4s, nghỉ sau 120 hành động, backoff khi thất bại.
- Chiến lược FlickJoy áp đúng rule: `NHÂN ĐÔI` tối đa **3 lần cho mỗi task**, sau đó bấm `Nhận ít hơn` và reset bộ đếm của task đó.
- Không có resource-id, không biết package đích trong policy — policy chỉ nhận "chuẩn bị bấm loại gì".

## Giao thức scrcpy dùng

- `adb reverse tcp:27183 localabstract:scrcpy`
- server chạy `com.genymobile.scrcpy.Server 5.0.1 ... send_frame_meta=false send_stream_meta=false`
- video socket: 64 byte tên thiết bị + raw H264 Annex-B → ffmpeg decode → OpenCV
- control socket: `INJECT_TOUCH_EVENT` (32 byte) để tap/swipe

## Giới hạn

- Cần adb và quyền chạy `app_process` qua adb shell (scrcpy dùng cơ chế này).
- OpenCV chỉ biết những gì có template/heuristic; khi app đổi giao diện cần cập nhật ảnh mẫu.
- `--dry-run` nên chạy trước khi dùng thật.
