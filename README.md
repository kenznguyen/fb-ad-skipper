# FB Ad Skipper

Repo chứa **hai bot độc lập**, mỗi bot nằm trong một thư mục riêng và tự build/chạy được mà không cần bot kia:

| Thư mục | Bot | Nền tảng |
|---|---|---|
| [`orb-quest-bot/`](orb-quest-bot/) | Orb Quest, Crystal Blast, Buble Crush — bấm banh màu, nhận thưởng, đóng quảng cáo | Android (Accessibility Service) |
| [`flickjoy-bot/`](flickjoy-bot/) | scrcpy bot (FlickJoy / StoryBlast) — đóng quảng cáo, nhận thưởng | Python + scrcpy (không cần Accessibility) |

## Dùng bot nào?

- Điện thoại đang chơi **Orb Quest / Crystal Blast / Buble Crush** → cài APK từ [`orb-quest-bot/`](orb-quest-bot/).
- Đang xem video trên **FlickJoy** (`com.popreels.dramas`) hoặc **StoryBlast** (`com.story.blast.video.play`) → chạy bot Python trong [`flickjoy-bot/`](flickjoy-bot/).

Hai bot không dùng chung code, không cần cài cùng lúc. Mỗi thư mục có README riêng hướng dẫn cài đặt và build.
