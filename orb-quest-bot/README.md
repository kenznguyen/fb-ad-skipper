# Orb Quest / Crystal Blast Ad Skipper

Ứng dụng Android cá nhân tự động chơi các game bấm banh: **Orb Quest**, **Crystal Blast**, **Buble Crush**. App tự bấm banh màu, nhận thưởng và bỏ qua quảng cáo bằng Accessibility Service.

Đây là một trong hai bot của repo; bot còn lại là [`flickjoy-bot/`](../flickjoy-bot/) (Python, cho FlickJoy/StoryBlast). Hai bot độc lập, không cần cài cùng lúc.

## Tính năng

- 🎯 Chụp màn hình và **phát hiện đúng các quả banh màu** trong khay banh (không bấm toạ độ ngẫu nhiên)
- 🔁 Vòng lặp tự động: bấm banh → popup nhận thưởng → bấm **Nhận** → đóng quảng cáo → chờ về màn hình chính → lặp lại
- ⚡ Tự động nhấn nút Skip/Close/X của nhiều SDK quảng cáo (ByteDance/Pangle, MBridge, AdMob, Unity, IronSource, Vungle, AppLovin...)
- 🚫 Tự bấm **Từ chối** khi game bật hộp thoại hệ thống "Cho phép ... mở TikTok/CH Play?"
- ↩️ Tự quay lại game nếu bị đưa sang Play Store/trình duyệt
- ⏱️ **Watchdog**: nếu quá 2 phút không có tiến triển (không đóng được quảng cáo / không hoàn thành nhiệm vụ) thì tự khởi động lại game
- 📊 Thống kê số quảng cáo đã bỏ qua
- 📝 Log real-time trong app
- 🔋 Chỉ hoạt động khi game mục tiêu đang chạy
- 🔮 Tự nhận diện game đang chạy để dùng đúng vùng khay banh (Orb Quest, Crystal Blast, Buble Crush)

## Cách hoạt động

1. Service theo dõi cửa sổ đang hiển thị. Khi game mục tiêu ở foreground, một nhịp xử lý định kỳ (~0,7 giây) sẽ chạy.
2. Mỗi nhịp kiểm tra theo thứ tự: nút **Nhận** → nút **đóng quảng cáo** → đang trong quảng cáo (chờ) → popup che game → nút **Chơi/Tiếp tục** → bấm banh.
3. Bấm banh dựa trên ảnh chụp màn hình: lọc pixel theo tông màu (vàng kim/xanh ngọc), co ảnh để lấy lõi từng quả banh, chọn ngẫu nhiên một quả.
4. Sau khi nhận thưởng/đóng quảng cáo, tạm dừng bấm banh ~5 giây để chờ game quay lại màn hình chính.
5. Nếu quá 2 phút không có tiến triển thật sự, watchdog khởi động lại game.

## Build

### Cách 1: GitHub Actions (Khuyến nghị)

1. Push code lên GitHub (repo private)
2. Vào tab **Actions** → chọn workflow **Build bots**
3. Nhấn **Run workflow**
4. Sau khi build xong, tải APK từ **Artifacts** (`OrbQuestAdSkipper-debug`)

### Cách 2: Android Studio

1. Mở thư mục `orb-quest-bot/` bằng Android Studio (Flamingo+)
2. Build → Build APK(s)

### Cách 3: dòng lệnh

```bash
cd orb-quest-bot
./gradlew assembleDebug
```

APK nằm ở `app/build/outputs/apk/debug/app-debug.apk`.

## Cài đặt

1. Cài APK lên điện thoại
2. Vào **Settings → Accessibility → Downloaded Apps**
3. Bật **FB Ad Skipper**
4. Xác nhận cấp quyền
5. Mở Orb Quest / Crystal Blast / Buble Crush — service sẽ tự động chạy

## Cấu trúc

- `app/` — Accessibility Service, vòng lặp nhận diện và bấm.
- `stealth/` — thư viện dùng chung: `AdDetector` (nhận diện nút đóng/nhận thưởng), timing chống phát hiện, điều khiển tài nguyên.

## Ghi chú kỹ thuật

- Vùng khay banh đã hiệu chuẩn theo từng game (Orb Quest: x `0.26–0.75`, y `0.60–0.82`; Crystal Blast/Buble Crush có vùng riêng theo tỉ lệ màn hình).
- Nhận diện banh không phụ thuộc độ sáng, nên vẫn hoạt động khi màn hình bị lớp phủ làm tối.
- Chỉ dùng cá nhân, không cần root.
- Nếu game đổi SDK quảng cáo, có thể cần thêm resource-id vào `stealth/src/main/java/com/personal/stealth/AdDetector.kt`.
