# FruitBlast Ad Skipper

Ứng dụng Android cá nhân tự động bỏ qua quảng cáo trong game **Fruit Blast** sử dụng Accessibility Service.

## Tính năng

- 🔍 Tự động phát hiện quảng cáo pop-up khi đang chơi Fruit Blast
- ⚡ Tự động nhấn nút Skip/Close/X trong vòng 100ms
- 🎯 Tự động bấm vào các quả banh ngẫu nhiên cho đến khi popup nhận thưởng hiện lên, sau đó tự bấm Nhận
- 📊 Thống kê số quảng cáo đã bỏ qua
- 📝 Log real-time trong app
- 🔋 Chỉ hoạt động khi Fruit Blast đang chạy

## Build

### Cách 1: GitHub Actions (Khuyến nghị)

1. Push code lên GitHub (repo private)
2. Vào tab **Actions** → chọn workflow **Build APK**
3. Nhấn **Run workflow**
4. Sau khi build xong, tải APK từ **Artifacts**

### Cách 2: Android Studio

1. Mở project bằng Android Studio (Flamingo+)
2. Build → Build APK(s)

## Cài đặt

1. Cài APK lên điện thoại
2. Vào **Settings → Accessibility → Downloaded Apps**
3. Bật **Fruit Blast Ad Skipper**
4. Xác nhận cấp quyền

## Lưu ý

- Chỉ dùng cá nhân
- Không cần root
- Nếu game dùng SDK quảng cáo khác, có thể cần thêm resource-id vào `AdDetector.kt`
