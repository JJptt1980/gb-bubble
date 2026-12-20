# GB子 聊天泡泡

**住在手機桌面上的 AI 夥伴。喊一聲，她就醒來跟你講話。**

[介紹頁](https://jjptt1980.github.io/gb-bubble/) · [下載 APK](https://github.com/JJptt1980/gb-bubble/releases) · [English](#english)

> 目前是測試版 v0.1.1。需要一台一直開著的 Apple 晶片 Mac，安裝時要會用終端機。

<img src="docs/img/office.webp" width="240" alt="辦公室 GB子"> <img src="docs/img/bolt.webp" width="240" alt="閃電降臨 GB子">

## 她會做什麼

- **喊得出來：** 說「出來吧，迴音 ACT2」或點泡泡，她就醒來，問你要幹嘛。
- **直接用講的：** 一來一往聊天，不跳對話框。她講到一半你插嘴，她就停下來聽。長按泡泡可以打字。
- **兩個角色：** 辦公室、閃電降臨，有甦醒動畫和講話動畫。
- **五種聲音：** 俏皮、日本腔、廣東腔（講的是廣東話）、低沉御姐、東北腔。
- **會查東西：** 新聞、天氣、維基百科。
- **有個性：** 直來直往、會回嘴。平常講話乾淨，你先講粗口她才會回。想改個性就改 `mac/persona.txt`。
- **大小可以調：** 50%～180%，可以拖到畫面上任何地方。

## 需要準備

| 東西 | 說明 |
|---|---|
| Android 手機 | 只在 vivo（Android 16）上實測過，需要 Android 12 以上 |
| Apple 晶片的 Mac | 只在 M1 Max 32GB 上實測過，要一直開著 |
| 硬碟空間 | 語音模型約 8GB |
| NVIDIA 金鑰 | 免費，到 [build.nvidia.com](https://build.nvidia.com) 申請 |

## 安裝

**1. Mac**（要先裝 [Homebrew](https://brew.sh)）

```bash
git clone https://github.com/JJptt1980/gb-bubble.git
```

```bash
cd gb-bubble/mac && ./setup.sh
```

把 NVIDIA 金鑰存進鑰匙圈，執行後貼上金鑰：

```bash
security add-generic-password -s nvidia-api-key -a "$USER" -w
```

```bash
./start.sh
```

畫面會印出這台 Mac 的位址，等一下要用。第一次啟動會下載語音模型，完成前先用「俏皮」這個聲音。

**2. 手機**

1. 到 [Releases](https://github.com/JJptt1980/gb-bubble/releases) 下載 APK 安裝。
2. 打開 GB子，把懸浮窗、麥克風、通知三個權限打開。
3. 在「Mac 位址」填剛才印出來的位址，按「測試連線」。
4. 按「顯示泡泡」。

手機和 Mac 要在同一個網路。出門也想用，可以兩邊都裝 Tailscale，再填 Mac 的 Tailscale 位址。

## 隱私，先看清楚

- **麥克風會一直開著**，這樣才聽得到你喊她。手機用音量判斷有沒有人講話，有的話就把那一句傳到**你自己的 Mac** 辨識，錄音不存檔。
- **聊天的文字會送到外面：** 回答由 NVIDIA 的免費 AI 產生；有設定 AMD 金鑰時，也會送到 AMD。查東西時，關鍵字會送到 Google 新聞、Open-Meteo（天氣）、維基百科等網站。
- **聲音：** 俏皮、東北腔會把回答的文字送到微軟；日本腔、廣東腔、低沉御姐在 Mac 上合成。廣東腔會多送一次給 AI，改成廣東話的講法。
- **聊天紀錄**存在手機 App 裡，以及 Mac 的 `~/.gb-bubble/`。
- **Mac 上的服務沒有密碼，也沒有加密。** 只在家裡這種信得過的網路使用，不要開放到網際網路上。

## 已知限制

- Mac 沒開、睡著或連不到，她就沒辦法聊天。
- 廣東腔和低沉御姐要等 2～3 秒才開口。
- 免費 AI 有時會答錯，也有用量限制。重要的事請自己查證。
- 還在想答案、沒出聲的時候，插嘴聽不到。

## 自己編譯

需要 JDK 21 和 Android SDK：

```bash
./gradlew assembleDebug
```

要把 Mac 位址直接包進 App，在 `local.properties` 加一行 `mac.hosts=你的位址`。

## 授權

- **程式：** [MIT](LICENSE)。
- **GB子 的圖、動畫和聲音範本：** JJptt 看板娘，AI 生成。不在 MIT 範圍內，請不要拿去當成別的角色或產品使用。
- **字型：** JJ Sans，SIL OFL 1.1，見 [OFL.txt](OFL.txt)。
- **語音模型**（由安裝程式下載，不在這個 repo 裡）：[Breeze-ASR-25](https://huggingface.co/MediaTek-Research/Breeze-ASR-25)、[Qwen3-TTS](https://huggingface.co/mlx-community/Qwen3-TTS-12Hz-1.7B-CustomVoice-8bit)、[VoxCPM2](https://huggingface.co/mlx-community/VoxCPM2-4bit)，都是 Apache-2.0。
- 微軟語音透過非官方套件 [edge-tts](https://github.com/rany2/edge-tts) 使用，哪天可能會失效。
- 喚醒詞是粉絲致敬，跟原作沒有關係。

---

## English

GB子 is an AI companion that lives in a floating bubble on your Android home screen. Say the wake phrase or tap her and she wakes up and talks with you by voice, in Taiwanese Mandarin. You can interrupt her mid-sentence.

Speech recognition and three of the five voices run on your own Apple Silicon Mac, which has to stay on. Chat text is sent to NVIDIA's free API (and AMD's, if you add a key). The other two voices use Microsoft's online speech. The Mac services have no password or encryption, so use them only on a network you trust.

This is an early test version (v0.1.1). Setup steps are in the Chinese section above. Code is MIT; the character art, animations and voice samples are not.
