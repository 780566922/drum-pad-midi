# 鼓垫 MIDI（PadMidi）

把 Android 平板变成一个能连电脑的鼓垫「乐器」：打开 App，手指敲屏幕上的鼓垫，
平板以标准 MIDI 信号（Note On / Note Off）发给电脑宿主软件；同时平板本地用真实采样发声。
无需 root，纯 Android 系统 API。

三种输出方式可同时开，互不冲突：

| 方式 | 传输 | 电脑端怎么接 |
|---|---|---|
| USB 外设 | 数据线 + 通知栏「USB 用途 → MIDI」 | 即插即用，电脑识别为「一加平板 3 Pro」 |
| Wi-Fi MIDI | 局域网 UDP（AppleMIDI / RTP-MIDI，RFC 6295） | 运行本仓库 [`bridge/`](bridge/) 里的 Mac 菜单栏转发程序（自带「罗乐松萌-Mac」会话和 CoreMIDI 虚拟端口）；也可用 macOS 音频 MIDI 设置里自建的「MIDI 网络」会话 |
| 蓝牙 MIDI | BLE GATT 广播/通知（BLE-MIDI 规范） | macOS：音频 MIDI 设置 → 窗口 → 显示 MIDI 工作室 → 双击蓝牙图标扫描连接；Windows 10+ 添加蓝牙设备 |

## 电脑端转发程序（Wi-Fi MIDI 接到 Mac）

Wi‑Fi MIDI 需要电脑端开一个 AppleMIDI 会话。本仓库 [`bridge/`](bridge/) 目录就是配套的 Mac 菜单栏转发程序（开源，GPL-2.0）：

- 发布一个名为 **罗乐松萌-Mac** 的 `_apple-midi._udp` 会话（UDP 5004 控制 / 5005 数据），接受 App 邀请并回心跳；
- 收到的鼓垫 MIDI 写进 CoreMIDI 虚拟输入源 **「平板鼓垫」**，宿主软件（罗乐松萌、Logic 等）里直接选这个输入即可；
- 没有窗口，菜单栏显示钢琴键盘图标：看状态/已收到条数、暂停/继续、改会话名和端口、登录自启、日志轮转与清空、卸载、退出；
- 安装：到 [Releases](../../releases) 下载 `padbridge-macos-v2.0.zip` 解压双击（或 `bridge/build_app.sh` 自行编译）；详见 [bridge/README.md](bridge/README.md)。

## 下载安装

到 [Releases](../../releases) 页下载 `drum-pad-midi-v*-release.apk`，传到平板点开安装（需允许安装未知来源应用）。
最低支持 Android 10（API 29）。电脑端 Wi‑Fi 转发程序下载 `padbridge-macos-v*.zip`。

> 一加/OPPO 平板如果走 USB MIDI 外设：插线后下拉通知栏，把「USB 用途」切成 MIDI。

## 界面

![界面截图](docs/screenshot.png)

- **顶部三行状态**：USB / Wi-Fi / 蓝牙三路输出各自的连接状态。
- **第一行开关**：`USB 外设`（自动扫描，点一下重扫）、`Wi-Fi MIDI`（点一下开/关，自动搜索电脑上的 MIDI 网络会话；长按可手填电脑 IP 兜底，默认端口 5004）、`蓝牙 MIDI`（点一下开/关）、`编排`（布局编辑模式）。
- **第二行开关**：`音源`（点一下循环切换 3 组内置音源并敲军鼓试听，长按看采样来源与许可）、`试听`（平板本地发声开关，默认开）。
- **右上角 `MIDI 通道 N`**：点一下在 1–16 通道间切换，长按重置回通道 10（GM 鼓组）。
- **4×4 网格**：13 个鼓件 + 3 个空位，默认排列见下表。空位是深色占位，演奏模式点它不发声。

### 默认鼓件与排列

|  | 第 1 列 | 第 2 列 | 第 3 列 | 第 4 列 |
|---|---|---|---|---|
| 第 1 行 | 强音镲 1 (#49) | 空 | 强音镲 2 (#55) | 钉钉镲帽 (#53) |
| 第 2 行 | 踩镲 (#42) | 嗵 1 (#50) | 嗵 2 (#48) | 钉钉镲 (#51) |
| 第 3 行 | 开音踩镲 (#46) | 传统小军鼓 (#38) | 军鼓边击 (#37) | 嗵 3 (#45) |
| 第 4 行 | 踏踩镲 (#44) | 空 | 底鼓 (#36) | 空 |

### 操作

- **演奏模式**：点鼓垫触发 MIDI（力度固定 110，见 `PadView.VELOCITY`），同时本地发声（如果「试听」开着）。
- **长按鼓垫**：改名 / 改 MIDI 音符号 / 恢复默认（存 SharedPreferences）。演奏模式下长按也可改名，编排模式下长按鼓垫直接进入改名。
- **编排模式**：点顶部 `编排` 打开，拖任意鼓件到任意格子（包括空位），松手即交换位置，顺序自动保存；长按 `编排` 清掉自定义布局、恢复默认排列。
- **改完想变成新的默认排列**：排完后执行 `adb shell run-as com.youwei.padmidi cat shared_prefs/padmidi.xml`，把 `custom_order` 里的 16 个数字填进 `MainActivity.LAYOUT_ORDER`。

## 内置鼓音源（真实采样）

音源采样来自开源鼓库 **AVL Drumkits**（The AVLinux Team，GPL v2，<http://www.bandshed.net/avldrumkits/>）：

| App 里的音源 | 原鼓库 | 对应鼓件 |
|---|---|---|
| 黑珍珠原声 | Black Pearl 套鼓 | Pearl 22″ 底鼓、Pearl 军鼓、Pearl 12/13/16 嗵鼓、Sabian 踩镲、Sabian AA 16″ / AAX 17″ 强音镲、Sabian AAX 20″ 钉钉镲及镲帽 |
| 红齐柏林 | Red Zeppelin 套鼓 | Ludwig 26″ 底鼓、Porkpie 军鼓、Ludwig 14 嗵鼓 / 16、18 落地嗵、Sabian 踩镲、Zildjian A 20″ / K 17″ 强音镲、Zildjian A 24″ 钉钉镲及镲帽 |
| 手鼓打击乐 | Gimme A Hand 打击乐包 | 箱鼓、木块、沙锤、邦戈鼓、铃鼓、拍手、响指、牛铃、响棒等 |

处理：每件取该鼓库的强力度层，裁掉前导静音、加 1.5ms 淡入，转 OGG Vorbis 放 `app/src/main/res/raw/`（共 39 个文件约 637KB），
运行时用 `SoundPool` 预加载、按鼓件和力度播放。手鼓组的映射是近似对应（如强音镲 1 → 拍手、钉钉镲 → 牛铃）。

## 代码结构

```
app/src/main/java/com/youwei/padmidi/
  MainActivity.java 界面与状态：16 格网格、三路输出开关、通道切换、编排/长按编辑、音源/试听芯片
  PadView.java      单个鼓垫自绘 View：按下/抬起/长按、拖拽高亮、空位占位；Note On/Off 回调
  DrumSfx.java      本地发声：SoundPool 预加载 res/raw 下 3 组 OGG 采样
  MidiOut.java      USB MIDI：MidiManager 扫描 → 名字带 Peripheral/外设 的设备 →
                    openDevice → openInputPort → port.send(bytes)
  RtpMidi.java      Wi-Fi MIDI（AppleMIDI 会话协议）：
                    控制端口 5004 + 数据端口 5005；
                    IN 邀请 → OK → 数据端口再邀请 → OK → 连接；
                    CK 时钟同步心跳；鼓垫消息打成 12 字节 RTP 头 + 命令段；
                    NsdManager 找 _apple-midi._udp 会话；也接受电脑发来的邀请当应答方；
                    自动发现规则：给会话名打分（含 罗乐松萌/mac/平板/鼓垫/padbridge/padmidi +10，
                    iPhone/iPad/iPod 等设备自身回声 -5 且不选），优先连电脑桥；
                    握手超时给候选记失败并冷却（6s×次数，上限 30s）后换下一个；
                    连着时发现更高分会话自动切过去；15s 巡检，发现被系统停掉就重搜；
                    每秒发 sync 心跳，8 秒收不到回包判为电脑断线，立即重连；
                    支持手动填目标 IP 强制连接（关开 Wi-Fi 后回到自动模式）
  BleMidi.java      蓝牙 MIDI：BluetoothGattServer 开 GATT 服务
                    03B80E5A-…-6CE34EC4C700 / 特征 7772E5DB-…-F2669D106BF3，
                    BLE 广播（含设备名），notify 发 [时间戳, 状态, 数据…]
app/src/main/res/drawable/ic_launcher.xml  图标
app/src/main/res/raw/{bp,rz,pc}_0..12.ogg  三组鼓音源采样
bridge/
  bridge.swift      macOS 菜单栏转发程序源码（AppKit 菜单栏 + CoreMIDI + BSD socket + NetService）
  AppIcon.icns      菜单栏应用图标
  build_app.sh      一键编译安装到 ~/Applications/平板MIDI桥.app
  README.md         转发程序说明（菜单、日志轮转、设置项、卸载）
```

## 自己改

- 改鼓件默认名称/音符/颜色：`MainActivity.DEFAULT_NAMES / DEFAULT_NOTES / PAD_COLORS`，默认排列：`LAYOUT_ORDER`（16 个下标，`-1` 为空位）
- 改力度：`PadView.VELOCITY`
- 加旋钮 / XY 触控板：`MainActivity.dispatchMidi(byte[], String)` 传任意 MIDI 字节即可同时走三路
- Wi-Fi 会话名：`RtpMidi.SESSION_NAME`（电脑的参与者列表里显示这个名字）
- BLE 的 MTU 默认 23，一包最多 5 字节 MIDI（鼓垫 3 字节够用）

## 构建

需要 JDK 17、Android SDK（platforms;android-36、build-tools;36.0.0），在 `local.properties` 里写 `sdk.dir=/你的/Android/sdk`。

```bash
./gradlew assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk

./gradlew assembleRelease
# 产物：app/build/outputs/apk/release/app-release.apk
```

Release 签名：把 keystore 放在工程根目录 `signing/keystore.jks`，并新建 `signing.properties`（已被 `.gitignore` 排除）：

```properties
storeFile=signing/keystore.jks
storePassword=******
keyAlias=padmidi
keyPassword=******
```

没有 `signing.properties` 时 release 包自动用 debug 签名，照样能装。

## 许可

代码以 **GPL-2.0** 许可开源（见 [LICENSE](LICENSE)），与内置采样所属的 AVL Drumkits（GPL v2）保持一致。