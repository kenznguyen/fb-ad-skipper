# Orb Quest Ad Skipper

Ứng dụng Android cá nhân tự động chơi Orb Quest: bấm banh màu, nhận thưởng và bỏ qua quảng cáo bằng Accessibility Service.

## Tính năng

- 🎯 Chụp màn hình và **phát hiện đúng các quả banh màu** trong khay banh (không bấm toạ độ ngẫu nhiên)
- 🔁 Vòng lặp tự động: bấm banh → popup nhận thưởng → bấm **Nhận** → đóng quảng cáo → chờ về màn hình chính → lặp lại
- ⚡ Tự động nhấn nút Skip/Close/X của nhiều SDK quảng cáo (ByteDance/Pangle, MBridge, AdMob, Unity, IronSource, Vungle, AppLovin...)
- 🚫 Tự bấm **Từ chối** khi game bật hộp thoại hệ thống "Cho phép ... mở TikTok/CH Play?"
- ↩️ Tự quay lại game nếu bị đưa sang Play Store/trình duyệt
- ⏱️ **Watchdog**: nếu quá 2 phút không có tiến triển (không đóng được quảng cáo / không hoàn thành nhiệm vụ) thì tự khởi động lại Orb Quest
- 📊 Thống kê số quảng cáo đã bỏ qua
- 📝 Log real-time trong app
- 🔋 Chỉ hoạt động khi Orb Quest đang chạy

## Cách hoạt động

1. Service theo dõi cửa sổ đang hiển thị. Khi Orb Quest ở foreground, một nhịp xử lý định kỳ (~0,7 giây) sẽ chạy.
2. Mỗi nhịp kiểm tra theo thứ tự: nút **Nhận** → nút **đóng quảng cáo** → đang trong quảng cáo (chờ) → popup che game → nút **Chơi/Tiếp tục** → bấm banh.
3. Bấm banh dựa trên ảnh chụp màn hình: lọc pixel theo tông màu (vàng kim/xanh ngọc), co ảnh để lấy lõi từng quả banh, chọn ngẫu nhiên một quả.
4. Sau khi nhận thưởng/đóng quảng cáo, tạm dừng bấm banh ~5 giây để chờ game quay lại màn hình chính.
5. Nếu quá 2 phút không có tiến triển thật sự, watchdog khởi động lại game.

## Build

### Cách 1: GitHub Actions (Khuyến nghị)

1. Push code lên GitHub (repo private)
2. Vào tab **Actions** → chọn workflow **Build APK**
3. Nhấn **Run workflow**
4. Sau khi build xong, tải APK từ **Artifacts** (`FruitBlastAdSkipper-debug`)

### Cách 2: Android Studio

1. Mở project bằng Android Studio (Flamingo+)
2. Build → Build APK(s)

## Cài đặt

1. Cài APK lên điện thoại
2. Vào **Settings → Accessibility → Downloaded Apps**
3. Bật **FB Ad Skipper**
4. Xác nhận cấp quyền
5. Mở **Orb Quest** — service sẽ tự động chạy

## Ghi chú kỹ thuật

- Vùng khay banh đã hiệu chuẩn theo màn hình Orb Quest: x `0.26–0.75`, y `0.60–0.82` (theo tỉ lệ màn hình).
- Nhận diện banh không phụ thuộc độ sáng, nên vẫn hoạt động khi màn hình bị lớp phủ làm tối.
- Chỉ dùng cá nhân, không cần root.
- Nếu game đổi SDK quảng cáo, có thể cần thêm resource-id vào `AdDetector.kt`.

---

## FlickJoy module (app riêng)

App `com.personal.flickadskipper` cài cạnh app game, dùng Accessibility Service riêng để đóng QC và nhận thưởng FlickJoy (`com.popreels.dramas`). Artifact CI: `FlickJoyAdSkipper-debug`.

### Xem & điều khiển từ xa (kiểu scrcpy)

Trong màn hình chính của FlickJoy Ad Skipper:

1. Nhấn **Bật xem từ xa** và cấp quyền ghi màn hình (MediaProjection).
2. App hiện link dạng `http://<IP điện thoại>:8765/?token=...` — chạm để copy.
3. Mở link trên thiết bị khác **cùng Wi-Fi**:
   - Trình duyệt xem màn hình trực tiếp qua MJPEG (`/mjpeg?token=...`).
   - Hoặc dùng `ffplay -f h264 http://<IP>:8765/stream?token=...` để xem luồng H264 độ trễ thấp.
4. Trên trang web có nút **Bật/Tắt module** và vùng log real-time. API:
   - `GET /api/status?token=...` — trạng thái module, số QC đã bỏ qua, log, `user` (profile).
   - `GET /api/toggle?token=...&enabled=true|false` — bật/tắt module FlickJoy.

Lưu ý: token được tạo ngẫu nhiên lần đầu và lưu trong app; chỉ dùng trên mạng tin cậy. Có thể cài app vào **profile công việc của Shelter** — remote vẫn hoạt động, và trường `user` trong `/api/status` cho biết đang chạy ở profile nào. Khi tắt công tắc trong app hoặc qua API, service FlickJoy dừng hoàn toàn (kể cả foreground notification).

### Stealth bot (không dùng Accessibility)

`python_stealth/` là luồng mới: bot Python thuần lấy màn hình qua **scrcpy**, nhận diện bằng **NumPy + Pillow**, bấm qua control socket của scrcpy. **Không cần Accessibility Service**. Xem [`python_stealth/README.md`](python_stealth/README.md) để cài đặt, cắt template ảnh mẫu và chạy thử `--dry-run`. Các module Android (`app`, `flickjoy`, `stealth`) được giữ lại làm bản cũ; luồng Python là cơ chế stealth thay thế.
