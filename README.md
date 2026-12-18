# 极播直播版

电视直播播放器：打开直达全屏续上次频道，上下换台，左右切线路。
默认 MPV 内核 + 极帧臻彩真人档，ExoPlayer 兜底。
线路并行竞速起播、好线路记忆、慢线降权、首帧超时自动切线；
源自动更新/测活/失效切换，失败明说。老人零维护，大字极简。

![设置](docs/intro-1-settings.svg)
![频道](docs/intro-2-channels.svg)
![设置-网络](docs/intro-3-settings-network.svg)
![设置-更新](docs/intro-4-settings-update.svg)

> 本仓库只开源代码，不内置、不分发任何直播源清单。
> 安装包内带保底清单开箱即看；自行构建请按
> `app/src/main/assets/source_config.example.json` 配置你自己的订阅。

戏言玩家 与 Muse 好大儿 共同制作。GPLv3 开源。

## 鸣谢
- amygoTV/MyTV（源自动维护流水线）https://github.com/amygoTV/MyTV
- CCSH/IPTV https://github.com/CCSH/IPTV
- vbskycn/iptv、zzgpy1/ITV（自动维护上游）
- minyoad/mytv-android（播放器形态）https://github.com/minyoad/mytv-android
- riyadmondol2006/TellyBari（零配置老人模式）https://github.com/riyadmondol2006/TellyBari/
- johnpc/telly（Compose TV / overlay）https://github.com/johnpc/telly
- TvWasm/autoEPG（公开 XMLTV 节目单）https://github.com/TvWasm/autoEPG
