# FB Ad Skipper

Repo chứa các bot và công cụ hỗ trợ, mỗi phần nằm trong thư mục riêng:

| Thư mục | Mô tả | Nền tảng |
|---|---|---|
| [`orb-quest-bot/`](orb-quest-bot/) | Orb Quest, Crystal Blast, Buble Crush — bấm banh màu, nhận thưởng, đóng quảng cáo | Android (Accessibility Service) |
| [`flickjoy-bot/`](flickjoy-bot/) | scrcpy bot (FlickJoy / StoryBlast) — đóng quảng cáo, nhận thưởng | Python + scrcpy (không cần Accessibility) |
| [`storyblast_shizuku/`](storyblast_shizuku/) | StoryBlast bot qua Shizuku/rish — không cần scrcpy/wireless debugging | Python + Shizuku |
| [`bot_manager/`](bot_manager/) | Bot Control Center — dashboard web local quản lý bot, cấu trúc adapter để thêm bot | Python stdlib (`127.0.0.1`) |

## Dùng bot nào?

- Điện thoại đang chơi **Orb Quest / Crystal Blast / Buble Crush** → cài APK từ [`orb-quest-bot/`](orb-quest-bot/).
- Đang xem video trên **FlickJoy** (`com.popreels.dramas`) hoặc **StoryBlast** (`com.story.blast.video.play`) qua scrcpy → chạy bot Python trong [`flickjoy-bot/`](flickjoy-bot/).
- Muốn chạy **StoryBlast** trực tiếp trên điện thoại qua Shizuku → dùng [`storyblast_shizuku/`](storyblast_shizuku/).

## Bot Control Center (dashboard)

Dashboard web local để start/stop/config, xem log, dumps, logcat cho bot (hiện hỗ trợ `storyblast_shizuku`, có thể thêm bot qua adapter).

```bash
cd /data/user/0/ai.antigem/files/home/fb-ad-skipper
python3 -m bot_manager --host 127.0.0.1 --port 8765
```

Mở `http://127.0.0.1:8765`. Dashboard chỉ bind local, dùng Python stdlib, không cần cài dependency ngoài.
