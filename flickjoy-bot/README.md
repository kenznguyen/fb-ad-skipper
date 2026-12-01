# scrcpy bot: FlickJoy / StoryBlast

Bot Python thuần: lấy màn hình qua **scrcpy**, nhận diện ảnh bằng **NumPy + Pillow** (API kiểu OpenCV, tương thích Android/Python 3.14 nơi không có wheel cv2), bấm qua **scrcpy control socket**. **Không dùng Accessibility Service**, không cần cài app skipper trên máy (chỉ cần adb).

Bot này tên là **scrcpy bot**, dùng chung cơ chế scrcpy cho cả **FlickJoy** (`com.popreels.dramas`) và **StoryBlast** (`com.story.blast.video.play`). Bot còn lại là [`orb-quest-bot/`](../orb-quest-bot/) (Android, cho Orb Quest/Crystal Blast). Hai bot độc lập, không cần cài cùng lúc.

## Cài đặt

```bash
# Android / Termux (môi trường hiện tại)
apt install python-numpy python-pillow ffmpeg

# Desktop
pip install -r requirements.txt
```

Lần đầu chạy, bot tự tải `scrcpy-server v5.0.1` từ GitHub về `~/.cache/stealth_bot/` và push vào `/data/local/tmp/stealth-scrcpy-server.jar`. File tải về (và cache) được kiểm SHA-256 của đúng release trước khi push; sai hash thì không chạy và cache hỏng bị xoá để tải lại.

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

Countdown kiểu `4s left to be rewarded` / `11s left to be rewarded` **chỉ là text hiển thị**: dù UI dump đã báo `closeButton` góc phải clickable, bot vẫn **không bấm**. Chỉ khi text chuyển thành `you have been rewarded` thì nút góc phải mới khả dụng. Sau đó bot **chủ động bấm skip/đóng** cho mọi mạng — UI dump là mắt vì frame scrcpy bị `FLAG_SECURE` chặn. Ví dụ thực tế trên Mintegral: nút có `content-desc="closeButton"`, bounds `[983,125][1052,194]` (clickable). Nút `Skip` giữa playable là CTA sang CH Play, không được dùng làm nút đóng (nếu không sẽ lặp `store → back → CTA`). Mintegral hay gặp chuỗi: bấm close góc phải lần 1 → hiện CTA giữa playable (`Install`, nút `>`/X không nhãn...) mở CH Play → cần bấm lại close góc phải lần 2. Bot không lặp vô hạn: close lần 1 chỉ một lần; sau đó bấm CTA giữa **tối đa 1 lần** (chỉ retry khi `note_result=false`) nếu chưa sang CH Play; về lại QC sau `back()` thì bấm lại cùng bounds góc phải đã latch dù dump sau mất node. Nếu dump không thấy node nhưng đã `you have been rewarded`, fallback bấm vùng góc phải trên — toạ độ chuẩn `(1005,159)` quy đổi theo độ phân giải thiết bị thật.

Chạy từ thư mục `flickjoy-bot/` (hoặc đặt `PYTHONPATH` tới thư mục này).

Không cần thiết bị, có thể chạy self-test logic:

```bash
python3 selftest.py
```

## Template nhận diện

Bot đọc ảnh trong `--templates`. Nếu không truyền, mặc định theo target: FlickJoy dùng `templates/`, StoryBlast dùng `templates/storyblast/`. **Tên file (không đuôi) là loại nút**:

| Tên file | Ý nghĩa |
|----------|---------|
| `close.png` | nút X/đóng quảng cáo |
| `double.png` | nút `NHÂN ĐÔI` |
| `less.png` | nút `Nhận ít hơn` |
| `claim.png` | nút `Nhận` / nhận thưởng ngày |

Cắt vùng nút từ `frame.png` ở trên, lưu vào thư mục template tương ứng. Cắt từ frame của **cùng `--max-size`** (mặc định 960); đổi `--max-size` thì phải cắt lại. Có thể có nhiều ảnh cho cùng một loại (`close_1.png`, `close_2.png`, `close_03.png` đều gom vào nhóm `close`). StoryBlast dùng chung nhịp `claim`/`close`/no-fill; nếu app có popup nhân đôi thì thêm `double*.png`/`less*.png` vào `templates/storyblast/` để bật rule tương tự FlickJoy. Ngoài template, bot còn có heuristic tìm nút X tròn ở góc màn hình.

### StoryBlast: auto-chain trên tab Clip nhanh

Mặc định `StoryBlastStrategy` **không bấm Piggy Bank** và **không bấm vào hình hộp quà trên feed**. Trước hết bot đặt **tốc độ phát `3.0x`**: UI dump báo nhãn `1.0X` + `Cài đặt tốc độ`, bot bấm parent clickable chứa nhãn (bounds thay đổi khi player hiện điều khiển), rồi chọn `3.0x` trong menu `Tốc độ Phát lại`. Video kết thúc thì popup thưởng tự mở; bot mới xử lý tiếp:

1. CLI đọc UI dump (`uiautomator dump`) ở thread nền; dump có thể mất 20–40s trên MIUI nhưng không chặn vòng quét frame. Bản mới nhất được dùng để nhận diện tốc độ phát và popup `Phần thưởng!`. Khi popup mở, UI hierarchy ẩn tab bar nên không đọc được trạng thái `Clip nhanh`; gate dùng package focus + chính popup này thay vì tab bar. Popup `Thưởng Đặc Biệt` (có đồng hồ) bị loại hoàn toàn.
2. Lấy bounds thật của nút `Nhận thưởng` (trên thiết bị quan sát được `[469,1479][697,1526]`, center `(583,1502)`), scale từ tọa độ thiết bị thật (`wm size`, ví dụ 1080×2400) sang tọa độ frame scrcpy. **Dwell ngẫu nhiên ngay trên popup** trước khi bấm (`--chain-delay` mặc định 12s, jitter ±20%), rồi bấm qua scrcpy control. Đây là chỗ dành thời gian giả người, không dời vào video QC.
3. Chờ QC như thường. Popup biến mất trước khi bấm thì reset; cooldown `--chain-cooldown` mặc định 90s giữa 2 lần nhận.
4. QC hiện `you have been rewarded` thì bấm ngay nút skip/đóng do UI dump báo (xem đoạn trên), không chờ phát hết video; nếu bấm lần đầu chưa đóng thì bấm lại cùng tọa độ (tối đa 3 lần). Không chờ tự đóng.

Lý do dùng UI dump: app hiện set `FLAG_SECURE` trên window nên scrcpy và `screencap` chỉ trả frame đen — nhận diện bằng màu/template không còn hoạt động. Đây không phải Accessibility Service; bot vẫn bấm qua control socket scrcpy. Tắt bằng `--no-auto-chain`; chỉnh `--chain-delay`, `--chain-cooldown`, `--chain-stage-timeout` (mặc định 60s — UI dump có thể mất 20–40s trên MIUI, bot bỏ qua dump cũ hơn ngưỡng này). Để thu thập XML, thêm `--capture-xml-dir <dir>`: mỗi UI dump của worker được lưu thành `stream_*.xml`, không chạy thêm `uiautomator dump` trong vòng chính. Chạy sạch nên dọn `am force-stop com.story.blast.video.play` + `am start` trước run, **không force-stop host**.

## Phân loại quảng cáo theo nhà cung cấp

`classify_ad_network(foreground)` map activity runtime → `AdNetworkProfile`. **Không phải stealth policy**: stealth không biết provider/package; chỉ `StoryBlastStrategy` dùng profile để chọn cơ chế.

| Profile | Nhận diện | Chính sách |
|---|---|---|
| AppLovin | `AppLovinFullscreenActivity`, `AppLovinFullscreenImmersiveActivity` | Luồng trước thưởng `1/2 → 2/2 → skip góc trái → CH Play → back → close`; heuristic X chỉ bật provider này; `pre_reward_store_flow=true` |
| Mintegral | `MBRewardVideoActivity`, `mbridge`, `Mintegral` | Không dùng heuristic chung; countdown không bấm; sau `you have been rewarded` close góc phải; close lần 1 → CTA giữa playable `Install` sang CH Play → `back()` → close lần 2; latch bounds; CTA tối đa 1 |
| Pangle | `TTFullWebActivity`, `TTReward`, `bytedance`, `OceanEngine`, `Pangle` | Không luồng pre-reward AppLovin; sau thưởng bấm nút dump/fallback góc phải |
| Bigo | `sg.bigo.ads`, `Bigo` | Không luồng pre-reward AppLovin; sau thưởng bấm nút dump/fallback góc phải |
| unknown | khác | Mặc định an toàn: chỉ bấm nút rõ ràng sau thưởng, không heuristic/CTA đặc thù |

Nút close `>`/X không nhãn ở góc phải được fallback sau `you have been rewarded`, nhưng countdown `...s left to be rewarded` vẫn không kích hoạt.

### FlickJoy (com.popreels.dramas)

Quan sát trên máy thật (Redmi M2012K10C, Android 13): QC thưởng fullscreen do **AppLovin** phục vụ (`AppLovinFullscreenActivity`); popup thưởng là `CongratulationActivity` (không phải `TaskGZActivity`); Pangle có `TTFullWebActivity` (web/endcard, `back()`), `TTRewardVideoActivity` (video thưởng, chờ), `TTFullScreenExpressVideoActivity` (fullscreen express, chờ); InMobi có `InMobiAdActivity`; app-open Pangle là `TTAppOpenAdActivity` (`back()`); CTA mở store là `com.xiaomi.market` (không phải CH Play). Trong lúc các activity này foreground, bot **không** tính `reward_wait` là no-fill, nhưng vẫn thử bấm nút đóng bằng template/heuristic."

## Cơ chế Stealth (độc lập với nhận diện)

- `stealth.py`: nhịp ngẫu nhiên theo từng loại hành động (`tap` 140–380ms, `claim` 1.8–4.5s, **`ad` tối thiểu 35s** cho các lần mở QC/no-fill, `flow` 300–800ms cho skip → CH Play → back, skip/đóng sau thưởng và đóng sau CH Play), jitter toạ độ ±8px, đôi khi "do dự" 0.7–2.4s, nghỉ sau 120 hành động, backoff khi thất bại. Khoảng chờ giả người đã dời sang popup Hộp quà (`--chain-delay`), nên sau thưởng đóng ngay bằng nhịp `flow`, không dùng `ad` 35s trong video.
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
