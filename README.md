# ReX

繁體中文 | [English](README.en.md)

aRacer RC X 系列 ECU 的 Android／iOS 即時儀表、資料記錄與即時調校 App。

**非官方**第三方工具，與 aRacer 無關。平常只讀（連線時會設定 ECU 要廣播哪些資料）；只有你按儀表控制鈕、開始調校後改表或用功能專頁、停止調校（會送出還沒送的修改），或自己確認改密碼、還原、QB 燒錄時才會寫進 ECU。

<img src="docs/screenshots/landscape.webp" alt="橫向進階儀表" width="960">

| 進階 | 巡航 | 監控 |
| :---: | :---: | :---: |
| <img src="docs/screenshots/advanced.webp" alt="進階" width="250"> | <img src="docs/screenshots/cruise.webp" alt="巡航" width="250"> | <img src="docs/screenshots/monitor.webp" alt="監控" width="250"> |

<details>
<summary>更多畫面</summary>

| 多通道示波 | 通道列表 |
| :---: | :---: |
| <img src="docs/screenshots/scope.webp" alt="多通道示波" width="300"> | <img src="docs/screenshots/channels.webp" alt="通道列表" width="300"> |

| 暗色主題 | 淺色主題 |
| :---: | :---: |
| <img src="docs/screenshots/red.webp" alt="暗色主題" width="300"> | <img src="docs/screenshots/light.webp" alt="淺色主題" width="300"> |

| 錄製紀錄 | 設定 |
| :---: | :---: |
| <img src="docs/screenshots/recordings.webp" alt="錄製紀錄" width="300"> | <img src="docs/screenshots/settings.webp" alt="設定" width="300"> |

| 即時調校 | 選表 |
| :---: | :---: |
| <img src="docs/screenshots/tune.webp" alt="即時調校" width="300"> | <img src="docs/screenshots/tables.webp" alt="選表" width="300"> |

</details>

## 功能

- 即時儀表、多通道示波、通道列表與故障碼
- 錄製 `.loga`（與 XTune 相容）、離線重播
- 儀表控制 MAP／AT／Pit／LC／TC／EB（依 ECU 型號與授權）
- 即時調校：油圖、單值與開關，油圖上顯示引擎目前位置；怠速、TPS 學習、快排等功能專頁（依型號）
- 還原原廠調校（調校包要是用官方原廠檔做的，而且開始調校時要整份讀回成功、備份存好並核對過）、改調校密碼
- 把 ECU 上讀到的內容存成調校檔（IO 設定取自調校包的範本，不是完整備份）
- QB 整顆燒錄（實驗功能）
- 跟電腦版 [XenoBrex](https://github.com/xeno-hf/XenoBrex) 同步（目前只有 Android）：取得調校包，也會把電腦還沒有的錄製傳過去（錄製可能含手機 GPS 路線）
- 介面：English、繁體中文、简体中文、日本語

## 下載

到 [Releases](https://github.com/xeno-hf/ReX/releases/latest) 下載：

- **Android 10+**：`.apk`，直接安裝
- **iOS 15+**：`-unsigned.ipa`，要用 Sideloadly、AltStore 等工具以自己的 Apple ID 簽署安裝

即時調校要先在調校頁匯入自己的 XTune（Android 版）安裝檔，或從 XenoBrex 同步。ReX 不附定義檔與金鑰。

**即時調校、還原、還原原廠調校、改調校密碼與 QB 燒錄都未經實車實測，風險自負。** 目前只有 Android 版的監控與儀表控制在 Mini X 實車用過。

## 使用教學

- [安裝、連線、儀表、錄製、調校](docs/guides/getting-started.md)
- [寫入 ECU 的保護與限制](docs/safety.md)
- 問題與想法：[Discussions](https://github.com/xeno-hf/ReX/discussions)

## 建置

需要 JDK 17+ 與 Android SDK（Platform 37.2）。

```sh
./gradlew :app:assembleRelease
```

未設定自己的簽章時，release 版會用 debug key 簽。

iOS 需要 macOS 與 Xcode，產出未簽章 IPA，請用自己的 Apple ID 簽章：

```sh
./rx-ios/app/build.sh device
```

## 授權

GPL-3.0，見 [LICENSE](LICENSE)。字型 Oxanium 採 SIL Open Font License。商標聲明見 [NOTICE.md](NOTICE.md)。
