# Stealth bot: scrcpy + NumPy/Pillow

Bot Python thuần: lấy màn hình qua **scrcpy**, nhận diện ảnh bằng **NumPy + Pillow** (API kiểu OpenCV, tương thích Android/Python 3.14 nơi không có wheel cv2), bấm qua **scrcpy control socket**. **Không dùng Accessibility Service**, không cần cài app skipper trên máy (chỉ cần adb).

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

# Chạy thật, 10 phút (khi dừng sẽ tự focus lại ai.antigem/.MainActivity)
python -m stealth_bot --target flickjoy --serial localhost:39771 --duration 600

# Không muốn focus lại app AntiGem
python -m stealth_bot --target flickjoy --serial localhost:39771 --no-restore-focus

# StoryBlast (com.story.blast.video.play)
python -m stealth_bot --target storyblast --serial localhost:39771 --dry-run --debug
python -m stealth_bot --target storyblast --serial localhost:39771 --duration 600
```

StoryBlast mở AppLovin playable fullscreen. Khi playable sang trang `2/2` và hết countdown, nút skip ở góc trên bên trái đẩy sang CH Play; bấm `back()` để quay lại trang quảng cáo thì nút đóng mới hiện ra. Bot xử lý đúng chu trình đó: chờ đủ 75s (`--skip-after`), bấm skip góc trái, vào CH Play thì `back()`, rồi bấm nút đóng (cũng lấy bounds từ UI dump vì frame scrcpy đen). Trong lúc ad chạy không báo no-fill (`--reward-wait` mặc định 120s cho target này).

Khảo sát `resources.arsc` trong APK thấy các mốc skip **không thống nhất theo mạng**: Pangle có `Skip after 5S` / `Bỏ qua sau %1$s giây`, Mintegral có `integer/mbridge_reward_activity_stay = 4952`, còn AppLovin có chuỗi `Ad will auto-close in _SEC_ s`. Chuỗi này chỉ là countdown hiển thị của creative: **không có quảng cáo nào tự đóng**. Luồng `skip góc trái → CH Play → back → close` (trước khi hết countdown trang `2/2`) chỉ bật cho AppLovin, giữ mốc 75s và override bằng `--skip-after`.

Sau khi QC báo `you have been rewarded`, bot **chủ động bấm nút skip/đóng** cho mọi mạng — UI dump là mắt vì frame scrcpy bị `FLAG_SECURE` chặn. Ví dụ thực tế trên Mintegral: nút có `content-desc="closeButton"`, bounds `[983,125][1052,194]` (clickable); webview playable chỉ có `resource-id="m-playable-skip"`, bounds `[954,112][1039,198]` (`clickable=false` nhưng tap qua scrcpy vẫn chạy). Bot ưu tiên nút clickable, latch cờ "đã thưởng" khi text biến mất ở dump sau, và giới hạn 3 lần bấm mỗi QC.

Chạy từ thư mục `python_stealth/` (hoặc đặt `PYTHONPATH` tới thư mục này).

Không cần thiết bị, có thể chạy self-test logic:

```bash
python3 selftest.py
```

## Template nhận diện

Bot đọc ảnh trong `--templates`. Nếu không truyền, mặc định theo target: FlickJoy/game dùng `templates/`, StoryBlast dùng `templates/storyblast/`. **Tên file (không đuôi) là loại nút**:

| Tên file | Ý nghĩa |
|----------|---------|
| `close.png` | nút X/đóng quảng cáo |
| `double.png` | nút `NHÂN ĐÔI` |
| `less.png` | nút `Nhận ít hơn` |
| `claim.png` | nút `Nhận` / nhận thưởng ngày |
| `reward.png` | nút nhận thưởng trong game |

Cắt vùng nút từ `frame.png` ở trên, lưu vào thư mục template tương ứng. Có thể có nhiều ảnh cho cùng một loại (`close_1.png`, `close_2.png`, `close_03.png` đều gom vào nhóm `close`). StoryBlast dùng chung nhịp `claim`/`close`/no-fill; nếu app có popup nhân đôi thì thêm `double*.png`/`less*.png` vào `templates/storyblast/` để bật rule tương tự FlickJoy. Ngoài template, bot còn có heuristic tìm nút X tròn ở góc màn hình và phát hiện banh vàng/xanh ngọc bằng HSV (cho module game).

### StoryBlast: auto-chain trên tab Clip nhanh

Mặc định `StoryBlastStrategy` **không bấm Piggy Bank**: nút đó mở popup `Thưởng Đặc Biệt` có đồng hồ ~14 giờ, không phải popup thưởng. Bot chỉ bấm khi popup **Hộp quà `Phần thưởng!`** xuất hiện:

1. CLI đọc UI dump (`uiautomator dump`) mỗi giây để nhận diện popup `Phần thưởng!`. Khi popup mở, UI hierarchy ẩn tab bar nên không đọc được trạng thái `Clip nhanh`; gate dùng package focus + chính popup này thay vì tab bar. Popup `Thưởng Đặc Biệt` (có đồng hồ) bị loại hoàn toàn.
2. Lấy bounds thật của nút `Nhận thưởng` (trên thiết bị quan sát được `[469,1479][697,1526]`, center `(583,1502)`), scale từ tọa độ device 1080×2400 sang tọa độ frame scrcpy, đợi `--chain-delay` (mặc định 3s) rồi bấm qua scrcpy control.
3. Chờ QC như thường. Popup biến mất trước khi bấm thì reset; cooldown `--chain-cooldown` mặc định 90s giữa 2 lần nhận.
4. QC hiện `you have been rewarded` thì bấm nút skip/đóng do UI dump báo (xem đoạn trên), rồi mới quay về feed. Không chờ tự đóng.

Lý do dùng UI dump: app hiện set `FLAG_SECURE` trên window nên scrcpy và `screencap` chỉ trả frame đen — nhận diện bằng màu/template không còn hoạt động. Đây không phải Accessibility Service; bot vẫn bấm qua control socket scrcpy. Tắt bằng `--no-auto-chain`; chỉnh `--chain-delay`, `--chain-cooldown`, `--chain-stage-timeout` (mặc định 60s — UI dump có thể mất 20–40s trên MIUI, bot bỏ qua dump cũ hơn ngưỡng này).

## Cơ chế Stealth (độc lập với nhận diện)

- `stealth.py`: nhịp ngẫu nhiên theo từng loại hành động (`tap` 140–380ms, `claim` 1.8–4.5s, **`ad` tối thiểu 35s** cho lần đóng QC thưởng, `flow` 300–800ms cho skip → CH Play → back và skip sau khi có thưởng), jitter toạ độ ±8px, đôi khi "do dự" 0.7–2.4s, nghỉ sau 120 hành động, backoff khi thất bại. Không dùng `ad` cho skip/back nếu không chuỗi bị kéo thêm ~70–110s.
- Chiến lược FlickJoy/StoryBlast áp chung rule no-fill: 3 lần QC không tải liên tiếp thì nghỉ 300s. FlickJoy áp thêm `NHÂN ĐÔI` tối đa **3 lần cho mỗi task**, rồi `Nhận ít hơn` và reset bộ đếm; StoryBlast chỉ áp rule đó khi có template `double`/`less`.
- Không có resource-id, không biết package đích trong policy — policy chỉ nhận "chuẩn bị bấm loại gì".

## Giao thức scrcpy dùng

- `adb forward tcp:27183 localabstract:scrcpy` (server dùng `tunnel_forward=true`)
- server chạy `com.genymobile.scrcpy.Server 5.0.1 ... send_frame_meta=false send_stream_meta=false send_dummy_byte=false`
- video socket: 64 byte tên thiết bị + raw H264 Annex-B → ffmpeg decode → NumPy/Pillow nhận diện
- control socket: `INJECT_TOUCH_EVENT` (32 byte) để tap/swipe; `BACK_OR_SCREEN_ON` phải gửi **2 message** (1 byte action DOWN rồi UP) vì scrcpy v5 inject KeyEvent theo từng action — chỉ gửi DOWN làm phím BACK bị giữ, không thoát CH Play được.

## Giới hạn

- Cần adb và quyền chạy `app_process` qua adb shell (scrcpy dùng cơ chế này).
- Bộ nhận diện chỉ biết những gì có template/heuristic; khi app đổi giao diện cần cập nhật ảnh mẫu.
- `--dry-run` nên chạy trước khi dùng thật.
