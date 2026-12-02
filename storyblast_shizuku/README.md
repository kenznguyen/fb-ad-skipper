# StoryBlast bot (Shizuku / rish)

Bot StoryBlast chạy trực tiếp trên điện thoại, dùng **Shizuku** (`rish`) để đọc UI dump và điều khiển tap/back. Không dùng scrcpy, không cần wireless debugging.

## Yêu cầu

- Shizuku app đã cài và **đang chạy** service.
- AntiGem (hoặc app chạy bot) đã được cấp quyền trong Shizuku.
- Python 3 có sẵn trong môi trường.

## Chạy

Từ thư mục gốc repo:

```bash
PYTHONPATH=/data/user/0/ai.antigem/files/home/fb-ad-skipper python3 -m storyblast_shizuku --dry-run --debug
```

Chạy thật:

```bash
PYTHONPATH=/data/user/0/ai.antigem/files/home/fb-ad-skipper python3 -m storyblast_shizuku --duration 600
```

## Ghi chú

- Bot đọc UI hierarchy qua `uiautomator dump` chạy bởi `rish` (Shizuku). StoryBlast có `FLAG_SECURE`, nên nhận diện dựa vào UI dump, không dùng ảnh màn hình.
- `--dry-run` chỉ log hành động, không bấm.
- Bot sẽ tự bấm "Nhận thưởng" ở popup Hộp quà, xử lý QC (skip/close/CTA/CH Play) theo logic đã port từ `flickjoy-bot/stealth_bot/strategies.py`.
- Nếu Shizuku chưa chạy, lệnh `rish` sẽ lỗi; hãy mở app Shizuku và khởi động service.