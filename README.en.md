# ReX

[繁體中文](README.md) | English

An Android/iOS real-time dashboard, data recorder and live-tuning app for aRacer RC X series ECUs.

**Unofficial** third-party tool, not affiliated with aRacer. It only reads (connecting does set which data the ECU broadcasts), except when you press a dashboard control, edit tables or use function pages after starting tuning, stop tuning (it sends anything not sent yet), or confirm a password change, a restore or the QB flash yourself.

<img src="docs/screenshots/landscape.webp" alt="Advanced landscape dashboard" width="960">

| Advanced | Cruise | Monitor |
| :---: | :---: | :---: |
| <img src="docs/screenshots/advanced.webp" alt="Advanced" width="250"> | <img src="docs/screenshots/cruise.webp" alt="Cruise" width="250"> | <img src="docs/screenshots/monitor.webp" alt="Monitor" width="250"> |

<details>
<summary>More screenshots</summary>

| Multi-channel scope | Channel list |
| :---: | :---: |
| <img src="docs/screenshots/scope.webp" alt="Multi-channel scope" width="300"> | <img src="docs/screenshots/channels.webp" alt="Channel list" width="300"> |

| Dark theme | Light theme |
| :---: | :---: |
| <img src="docs/screenshots/red.webp" alt="Dark theme" width="300"> | <img src="docs/screenshots/light.webp" alt="Light theme" width="300"> |

| Recordings | Settings |
| :---: | :---: |
| <img src="docs/screenshots/recordings.webp" alt="Recordings" width="300"> | <img src="docs/screenshots/settings.webp" alt="Settings" width="300"> |

| Live tuning | Table list |
| :---: | :---: |
| <img src="docs/screenshots/tune.webp" alt="Live tuning" width="300"> | <img src="docs/screenshots/tables.webp" alt="Table list" width="300"> |

</details>

## Features

- Live dashboard, multi-channel scope, channel list and trouble codes
- `.loga` recording (XTune-compatible) with offline playback
- Dashboard controls MAP / AT / Pit / LC / TC / EB (depending on ECU model and licensing)
- Live tuning: maps, single values and switches, with the engine's current position on the map; function pages for idle, TPS learning, quick shifter and more (depending on model)
- Restore the stock tune (the tuning pack must have been made from the official stock file, and tuning must have started with a complete read-back and a saved, verified backup), change the tuning password
- Save what was read from the ECU as a tune file (its IO configuration comes from the tuning pack's template; it is not a complete backup)
- QB full flash (experimental)
- Sync with the desktop app [XenoBrex](https://github.com/xeno-hf/XenoBrex) (Android only for now): gets the tuning pack and also sends recordings the computer doesn't have yet (recordings may contain the phone's GPS route)
- English, Traditional Chinese, Simplified Chinese, Japanese

## Download

From [Releases](https://github.com/xeno-hf/ReX/releases/latest):

- **Android 10+**: the `.apk`; install it directly
- **iOS 15+**: the `-unsigned.ipa`; sign and install it with your own Apple ID using Sideloadly, AltStore or similar

For live tuning, import your own XTune package (Android) on the Tune tab, or sync from XenoBrex. ReX ships no definition files or keys.

**Live tuning, restore, stock-tune restore, the tuning password change and the QB flash are untested on a real vehicle; use them at your own risk.** So far only monitoring and dashboard controls on Android have been used on a real Mini X.

## Guides

- [Install, connect, dashboard, recording, tuning](docs/guides/getting-started.en.md)
- [Write protection and limits](docs/safety.en.md)
- Questions and ideas: [Discussions](https://github.com/xeno-hf/ReX/discussions)

## Build

Requires JDK 17+ and the Android SDK (Platform 37.2).

```sh
./gradlew :app:assembleRelease
```

The default release build uses a debug key unless you configure your own signing.

iOS requires macOS and Xcode and produces an unsigned IPA; sign it with your own Apple ID:

```sh
./rx-ios/app/build.sh device
```

## License

GPL-3.0; see [LICENSE](LICENSE). The Oxanium font is under the SIL Open Font License. See [NOTICE.md](NOTICE.md) for trademark notices.
