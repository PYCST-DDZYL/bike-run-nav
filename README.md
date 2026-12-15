# 骑行/跑步（Bike/Run）

**中文** · [English](docs/README_EN.md)

给 **Rokid（乐奇）AR 眼镜** 用的免费骑行和跑步导航，主要面向海外用户。手机负责定位、搜索和算路，眼镜上显示类似国内乐奇导航的 HUD 画面：转向箭头、离路口的距离、要进入的道路、车头朝上的小地图、车速、剩余距离和预计到达时间。

**完全免费**：不需要 Google Maps API Key，也不需要注册任何账号。地图数据来自 OpenStreetMap，路线由 OSRM 计算，地点搜索用 Photon / Nominatim。

> Free cycling and running navigation for Rokid AR glasses. English guide: [docs/README_EN.md](docs/README_EN.md).

| 转弯前 | 环岛 | 偏离路线 |
|:---:|:---:|:---:|
| ![转弯](docs/images/hud-turn.png) | ![环岛](docs/images/hud-roundabout.png) | ![重新规划](docs/images/hud-reroute.png) |

**完整的功能介绍和截图见 [docs/功能介绍.md](docs/功能介绍.md)。**

## 两个安装包：中文版和英文版

每次发布都有两套安装包，功能完全一样，只是打开时的语言不同：

- **中文版**：软件名"骑行/跑步"，打开就是中文界面和中文语音，不管手机系统是什么语言。
- **英文版**：软件名"Bike/Run"，打开就是英文。

两个版本都可以在设置里随时切换语言；装了一个再装另一个会直接覆盖，收藏和设置保留。

## 功能

- **骑行 / 跑步两种模式**：手机首页一键切换，也可以在眼镜上切换（没在导航时，镜框左右滑一下，再点一下确认）。
  - 跑步优先走人行道、步道和公园小路；转弯提示按跑步速度提前（约 150 米和 40 米）。
  - **过马路提醒**：用 OpenStreetMap 道路数据找出路线经过的每一处车行道，约 40 米前语音提醒（红绿灯路口、主干道、小路分开说），眼镜上亮起横条并画出斑马线。
  - 跑步时用手机计步稳住位置：GPS 漂移或断几秒时位置不乱跳、不停住。
- **定位**：同时用手机的融合定位（安卓 12+，高精度）和 GPS，每秒挑更准的那个；定位变差时语音提醒一次。
- **箭头跟着头转**：眼镜地图上的小箭头指向你眼睛朝的方向（360 度）。眼镜的陀螺仪测转头，手机 GPS 的前进方向校准漂移；开始导航后马上跟着头转，跑起来几秒后用 GPS 前进方向校准；头转过 12 度才会歪，直跑时不会乱歪。
- **眼镜断开有提醒**：导航中眼镜和手机断开，眼镜响提示音并保留最后的转弯，语音改由手机播报；重新连上后再提示一次。
- 骑行路线规划（OSRM 自行车路线）。骑错路约 5 秒就会发现并自动重新规划。
- 眼镜上的位置贴着路线显示，箭头跟着道路方向，到路口的距离平滑倒数，等红灯时不乱跳。
- 语音提示按"听到时"的位置计算（扣掉定位和播放延迟），说"前方 50 米"就是真的 50 米。
- 中文语音播报转弯：
  - 默认在**眼镜扬声器**播放，眼镜没连上时改用手机。
  - 两个路口挨得近时，会提前说"随后右转"。
  - 用手机播放时会自动压低音乐。
- 眼镜 HUD：
  - 大转向箭头，环岛会显示第几出口。
  - 离路口的距离，以及要进入的道路名。
  - 车头朝上的路线小地图，轻点触控板可缩放。
  - 车速、剩余距离、预计到达时间。
- 开始导航、接近路口时自动唤醒眼镜屏幕。可选**省电模式**：离路口远时允许熄屏。
- 手机通知栏和锁屏显示下一个转弯。
- **中文 / English**：界面、语音、眼镜画面都支持两种语言，默认跟随系统语言，可随时切换。
- 骑到一半手机端被系统关掉，重新打开点"继续上次导航"即可接着骑。没有网络时用开始导航时保存的路线。
- 往返、绕圈路线（终点在起点附近、路线经过同一路口两次）判断不会错乱。
- 三种连接方式，哪个先连上用哪个：
  - 手机热点或同一 Wi-Fi（TCP，加 UDP 广播自动发现）。
  - 低功耗蓝牙（BLE）：**不需要配对**，手机开着蓝牙就能连。
  - 经典蓝牙 RFCOMM（眼镜和手机配对过时使用）。
- 眼镜重启后大约一分钟内自动启动并重新连接，不用手动打开。
- 常去地点：点 ☆ 收藏、点 ★ 删除，收藏的地点排在最上面。
- 点一下地点就出发，眼镜同步显示；设置里的"模拟模式"可以在家沿整条路线预览一遍。模拟需要手机至少定位过一次；没有实时定位时会从上次定位的位置出发。
- 眼镜端内置手机端安装包。手机浏览器打开眼镜屏幕上显示的地址就能下载。

## 硬件 / 系统

- 手机：Android 9+，需要 GPS。在三星 Galaxy S24+ 和 A55 上实测。
  - 不需要谷歌服务：有融合定位就一起用，没有就只用手机自带 GPS。
  - 不支持 iPhone：手机端只有安卓版。
- 眼镜：Rokid 眼镜（Android 12，480×640 单色绿屏），实测机型为 RV101。其他能装 APK 的安卓眼镜理论上也能用。

## 目录

```
common/   两端共用：协议常量、地理计算
phone/    手机端：定位、搜索、算路、语音、向眼镜推送
glasses/  眼镜端：连接手机、HUD 绘制、自动唤醒
build.ps1 不依赖 Gradle 的构建脚本（aapt2 + javac + d8 + apksigner）
安装包/   中文版/使用说明.txt、English/README.txt（APK 构建后放进去，不提交）
```

## 构建

需要：
- Android SDK：build-tools 35.0.0、platforms android-36。
- JDK 17。
- Windows PowerShell。

```powershell
# 设置 ANDROID_HOME 和 JAVA_HOME，或者新建 build.local.ps1：
#   $AndroidSdk = "C:\path\to\android-sdk"; $Jdk = "C:\path\to\jdk-17"; $KsPass = "your-password"
.\build.ps1
# 输出：out\zh\（中文版）和 out\en\（英文版），各有 qixing-phone.apk、qixing-glasses.apk
```

第一次构建会在 `signing/` 下生成本地签名密钥。这个密钥不要提交到仓库。

## 安装

准备：一台电脑，装好 [Android platform-tools](https://developer.android.com/tools/releases/platform-tools)（里面有 `adb`）；眼镜打开 USB 调试，用数据线连到电脑，`adb devices` 能看到眼镜。电脑只在第一次给眼镜装软件时需要，以后骑行不用电脑。

安装包在 [最新版本（Releases）](https://github.com/PYCST-DDZYL/bike-run-nav/releases/latest) 里下载，中文版和英文版任选一套（手机端和眼镜端选同一种语言）。

1. 用 adb 把 `qixing-glasses.apk` 装到眼镜上，然后执行一次下面的命令（允许弹出画面、不被省电停掉、可以连蓝牙）：
   ```
   adb install qixing-glasses.apk
   adb shell appops set com.qixing.hud.glasses SYSTEM_ALERT_WINDOW allow
   adb shell dumpsys deviceidle whitelist +com.qixing.hud.glasses
   adb shell pm grant com.qixing.hud.glasses android.permission.BLUETOOTH_CONNECT
   adb shell pm grant com.qixing.hud.glasses android.permission.BLUETOOTH_ADVERTISE
   ```
2. 把 `qixing-phone.apk` 装到手机上。可以直接装，也可以用手机浏览器打开眼镜上显示的地址下载。
3. 手机打开「骑行/跑步」，权限全部允许（包括"身体活动"，跑步计步用），并允许"忽略电池优化"。
   小米、华为、荣耀、OPPO、vivo 等手机省电管得严，骑行中可能把后台导航关掉：还要在手机设置里把「骑行/跑步」设成"允许后台运行"/"电池不限制"，必要时在最近任务里把它锁定。
4. 让眼镜连上手机：
   - 手机开热点，眼镜连上这个热点；或者
   - 打开手机蓝牙（不需要配对，两边的软件开着就会自己连上）。
   
   手机界面显示"眼镜：已连接"就可以了。
5. 搜索目的地（英文地名最容易搜到，也支持直接输入 `纬度,经度`），点一下地点就出发。
   坐标支持全球有效范围：纬度 -90～90、经度 -180～180；超出范围会在手机上提示，不会发起路线请求。

## 通信协议

两端之间传 UTF-8 JSON，一行一条消息。

| 通道 | 说明 |
|---|---|
| TCP 47800 | 手机端监听，眼镜端连接 |
| UDP 47801 | 手机端每 2 秒广播 `QXHUD1:`，供眼镜端发现 |
| HTTP 47802 | 眼镜端提供手机端 APK 下载 |
| 蓝牙 RFCOMM | UUID `6b1c2a50-4b6e-4f0e-9d3a-7f1c5e2b8a41` |
| 低功耗蓝牙 | 眼镜端广播厂商数据 `0xFFFF`：`QXH1` + 2 字节 L2CAP 通道号；手机端扫描到后连接这个通道 |

消息类型：
- `route`：路线点 `pts` 和转向点 `steps`。
- `state`：大约每秒一条，包含位置、车速、下一个动作、距离、剩余里程、预计到达时间、省电开关 `eco`、语言 `lang`（`zh` / `en`）等。
- `say`：语音片段，16 位单声道 PCM，Base64 编码，`rate` 是采样率。
- `ping`：保活。
- 眼镜发给手机：`{"type":"sport","v":"run"}`（在眼镜上选了骑行/跑步）。
- `state` 里跑步时还有 `sport`、到下一处过马路的距离 `xd` 和类型 `xk`（1 主干道，2 红绿灯）。

## 安全提示

同一个 Wi-Fi 里的设备都能连到手机端的 47800 端口，读取导航数据（包括位置）。建议用手机热点或蓝牙连接眼镜，不要在公共 Wi-Fi 下使用。

免配对的蓝牙连接没有加密和身份验证：附近（约 10 米内）同样运行本软件的设备理论上也能连上。

## 使用的免费服务

请遵守各服务的使用政策，不要拿来做大批量请求：

- 路线：[routing.openstreetmap.de](https://routing.openstreetmap.de/)（FOSSGIS OSRM），备用 router.project-osrm.org
- 搜索：[Photon](https://photon.komoot.io/)（komoot），备用 [Nominatim](https://nominatim.org/)
- 过马路数据：[Overpass API](https://overpass-api.de/)（OpenStreetMap 道路数据），备用 overpass.private.coffee、overpass.kumi.systems
- 地图数据 © [OpenStreetMap](https://www.openstreetmap.org/copyright) 贡献者，ODbL 许可

## 免责声明

- 骑车和跑步时请以看路为主，眼镜画面和语音提示只是辅助。过马路一定要自己看灯、看车。
- 本项目和 Rokid / 乐奇官方无关。Rokid 是其各自所有者的商标。

## 许可

[MIT](LICENSE)
