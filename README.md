<div><picture><source media="(prefers-color-scheme: dark)" srcset="assets/readme/amber-hero.svg"><img width="100%" align="top" alt="ReDisplay · 轻巧易用，一线畅联 · 一根 USB 线，将安卓平板变为 Windows 高刷副屏" src="assets/readme/paper-hero.svg"></picture><br><a href="https://github.com/R1TAP/ReDisplay/releases/download/V1.3.7/ReDisplay-v1.3.7-Setup-Win64.exe"><picture><source media="(prefers-color-scheme: dark)" srcset="assets/readme/amber-setup.svg"><img width="32%" align="top" alt="下载安装包" src="assets/readme/paper-setup.svg"></picture></a><a href="https://github.com/R1TAP/ReDisplay/releases/download/V1.3.7/ReDisplay-v1.3.7-Win64.zip"><picture><source media="(prefers-color-scheme: dark)" srcset="assets/readme/amber-zip.svg"><img width="30%" align="top" alt="便携版 ZIP" src="assets/readme/paper-zip.svg"></picture></a><a href="https://github.com/R1TAP/ReDisplay/releases/latest"><picture><source media="(prefers-color-scheme: dark)" srcset="assets/readme/amber-release.svg"><img width="38%" align="top" alt="最新发行说明" src="assets/readme/paper-release.svg"></picture></a><br><a href="https://www.bilibili.com/video/BV1FB1vzPEbJ"><picture><source media="(prefers-color-scheme: dark)" srcset="assets/readme/amber-bili.svg"><img width="50%" align="top" alt="哔哩哔哩演示" src="assets/readme/paper-bili.svg"></picture></a><a href="https://www.youtube.com/watch?v=YF56zxihkGw"><picture><source media="(prefers-color-scheme: dark)" srcset="assets/readme/amber-yt.svg"><img width="50%" align="top" alt="YouTube 演示" src="assets/readme/paper-yt.svg"></picture></a></div>

## 🕹️ ReDisplay 有什么用？

### 工作区不够大？窗口总是互相遮挡？
-  **轻松的将你的工作区扩展到设备上**，用你的新副屏浏览文件，关注消息，或者干脆挂着歌词放松一下，**ReDisplay** 随时为你扩展工作区，提升你的工作效率。
### 配置副屏太麻烦？经常离开工位？
- **即插即拔的快捷操作**，解放双手，一键识别并配置副屏，随心设置你喜欢的使用方式，**ReDisplay** 可以随你的设备开机启动，也可在你接入设备时自动连接。
### 签署文件，记录笔记，或者只想写写画画？
- **多指触摸和压感手写笔全面支持**，拿起你的笔，将设备接入电脑，即刻开始天马行空，**ReDisplay** 将你的设备化身数位屏，帮助你随时随地落地灵感，书写创意。

<details>
<summary> 👓 探索 ReDisplay 的更多能力？ </summary>

### 让我的 NUC/无头主机 也能大放异彩？
- 仅需一次设置，**为你的 无头主机/NUC 搭配便携屏幕**，无需购置便携屏，将您的设备插入主机，ReDisplay 将随您的设备启动并自动连接主机。

</details>

### 以及 ... 更流畅的副屏体验，更美观的UI界面，更低的设备占用，尽在 ReDisplay

## 🚀 快速上手 ReDisplay

### 1. 检查您的设备

- **操作系统**：Windows 10 或 Windows 11
- **硬件设备**：**NVIDIA 显卡**（需支持 NVENC，驱动版本 610.00+）
- **安卓设备**：**骁龙**处理器， Android 11或更高
- **高速线材**：支持**数据传输**的线材 (推荐 USB 3.2 Gen 2 或更高)

### 2. 快速首次连接
- **下载并安装ReDisplay**：点击上方「下载安装包」，完成安装。
- **完成 ADB 下载**：在 ReDisplay 的「连接」页选择「设置 ADB」→「同意并下载」。
- **开启安卓调试**：安卓端「设置」→「开发者选项」→ 开启「USB 调试」。
- **插入线材，即刻畅联**：插入您的线材，按提示信任设备，随后一键畅联！

<details>
<summary> ⚙️ 遇到问题？ </summary>

- **设备列表为空？**：确认数据线支持数据传输，解锁平板，查看是否有 USB 调试授权提示，点击「刷新」。

- **分辨率异常？**：先于「连接检查」页面「适配设备」，给予管理员权限，ReDisplay 将为您的设备自动适配分辨率

- **缺少运行库？**：需要 [Visual C++ x64 Redistributable](https://learn.microsoft.com/en-us/cpp/windows/latest-supported-vc-redist)。

- **缺少 ADB 或自动下载出错？**：需要 [Android SDK Platform-Tools](https://developer.android.com/tools/releases/platform-tools)

</details>

## 🎉 版本维护 V1.3.8

### 与 V1.3.7 相比

- **连接检查**：可管理 Android 应用、查看 ADB 状态、更新 ADB 及检查 NVENC 驱动接口。编码仍使用 NVIDIA NVENC H.264。
- **故障排查**：提供已知故障的简易排查指南，并可在「诊断 → 报告与日志」查看简要和详细日志或分享报错信息。
- **选项状态记忆**：按设备记忆选项状态

### 与 V1.3.6 相比

- **全新的等待界面**：设计、质感，始终如一
- **OLED屏幕保护**：全新的智能熄屏机制，可降低OLED设备老化风险
- **休眠时熄屏设备**：使设备随电脑休眠熄屏。（同时开启「断线自动重连」则电脑唤醒时将尝试恢复投屏。）
- **改善 ADB 兼容性**：安装安卓客户端时，若当前命令不受支持，将自动尝试旧版安装方式。

### 与 V1.3.5 相比

- **修复开机连接**：修复了开机时异常占用ADB导致连接失败的问题，现在终端插入 USB 并随电脑重启时，将为 ADB 首次扫描预留最多 15 秒。
- **减少重复查询**：修复了重复轮询的问题，现在连接页、后台轮询与串流启动将共用正在进行的设备扫描。
- **精确连接状态**：修复了连接状态问题
- **优化性能诊断**：完善了逐帧追踪的日志格式。

<details>
<summary>🛠️ 查看历史更新</summary>

### 与 V1.3.4 相比

- **支持插入即连**：可开启「自动投屏」相关功能，此后将记忆设备，插入对应设备时自动启动串流。
- **支持开机启动**：可开启 Windows 登录时启动，ReDisplay 将随登录启动在托盘。
- **无头主机支持**：同时开启「插入设备后自动投屏」与「开机自启动」，即可在无头主机开机时自动开启串流。
- **自动速率测试**：已授权设备接入后将自动测试线材速率。
- **多样安装方式**：提供安装程序与便携版压缩包。
- 修复已知问题

> 使用「无头主机支持」功能前，请先配置 ADB 和虚拟显示驱动，并安装 Android 客户端。

### 与 V1.3.2 相比

- **显著性能优化**：迄今为止最强的“呈现保留率”优化。

| 批次 | 版本 | Surface 提交 | SF 呈现 | 呈现保留率 |
|:---:|:---:|:---:|:---:|:---:|
| A | V1.2.1 | 112.62 | 98.68 | 87.6% |
| A | V1.2.2 | 112.46 | 106.39 | 94.6% |
| A | V1.3.3 | 113.81 | 106.13 | 93.2% |
| A | V1.3.4 | 112.95 | **111.31** | **98.5%** |

- **方向自动适配**：启动串流时将自动跟随 Android 设备当前方向。
- **动态屏幕扩展**：可选的「自动关闭 Win 扩展屏」功能。

### 与 V1.2.1 相比

- **触控与手写**：增加对（多指）触摸和（压感）手写笔的支持，从 Android 设备直接操控 Windows。
- **码率热调整**：调整码率时可在线应用，无需重载画面。
- **刷新率调度**：默认优先匹配设备支持的刷新率，按解码器启用低延迟模式。
- **会话可认证**：连接使用独立的会话端点和密钥，更安全的通信机制。
- **布局更清晰**：全新的遥测页面，层次分明，层级重构。
- **Android 界面更新**：全新的安卓端UI/UX，始终简洁易用，清爽流畅

</details>

## ✨ 功能/特性

- **2.8K 180+ Hz**：“拉满”帧率画质
- **硬件编码 < 3ms**：针对硬件优化
- **全链路 < 15ms**：灵动无感延迟
- **参数随心调控**：参数自主可控
- **设备输入回传**：触控手写支持
- **实时状态遥测**：完整性能报告
- **智能设备握手**：自动适配驱动
- **线材实时测速**：可视链路速率
- **软件开箱即用**：解压即可运行
- **MD 设计风格**：界面清爽统一
- **自动设备唤醒**：亮屏无需解锁
- **自动重连常驻**：断线自动恢复
- **多设备热插拔**：插拔即连即用
- **中英双语切换**：语言一键切换
- **多彩配色随心**：主题自由搭配

## 📊 实测数据

Windows 11 24H2 + Android 16 + USB 3.2 Gen2 下：

### 性能演进

| 版本 | 目标 FPS | 有效轮数 | 图层呈现 FPS | 呈现间隔 P95 | 间隔 > 12.5 ms | 图层就绪至呈现 P95 |
| :---: | ---: | ---: | ---: | ---: | ---: | ---: |
| V1.0.0 | 120 | 5 | 85.56 | 16.67 ms | 39.52% | 15.85 ms |
| V1.2.1 | 120 | 5 | **110.23** | 16.67 ms | 8.72% | 14.90 ms |
| **V1.3.0** | 120 | 5 | 108.91 | 16.67 ms | 10.11% | **14.31 ms** |

### 版本优化

在引入大量新功能的前提下，V1.3.X 保持了 V1.2.1 的高水准，且我们着重优化了编码P95水平

| 目标 FPS | 版本 | Host 发送 FPS | Android 提交 FPS | 图层呈现 FPS | 呈现间隔 P95 | 编码 P95 |
| :---: | :---: | :---: | :---: | :---: | :---: | :---: |
|120|V1.1.0|120.0|120.0|116.69|8.33–16.67 ms|3.60 ms|
|120|V1.2.0|120.0|119.9|**119.01**|**8.33 ms**|3.62 ms|
|120|**V1.3.0**|119.8|119.9|113.11|16.67 ms|**2.81 ms**|
|180|V1.1.0|179.8|179.6|179.38|8.33 ms|2.72 ms|
|180|V1.2.0|179.9|179.8|**179.60**|8.33 ms|2.71 ms|
|180|**V1.3.0**|180.1|**179.8**|179.34|8.33 ms|**2.68 ms**|

## 📐 低延迟架构


```
[ Windows Desktop ]
         |
         ▼
(Stage 1) IddCx → Windows DWM
         |
         ▼
(Stage 2) Windows.Graphics.Capture
         |
         ▼
(Stage 3) NVIDIA NVENC (P1) 
         |
         ▼
(Stage 4) Host TCP
         |  (USB 3.2 Gen 2 (+) ) Cable
         ▼
(Stage 5) Android ADB Tunnel TCP
         |
         ▼
(Stage 6) Qualcomm Snapdragon MediaCodec
         |
         ▼
(Stage 7) SurfaceFlinger
```

### 🔧 更多层级优化

- **WGC 多缓冲管线 —— W.G.C 3-Buffer Drop-to-Latest Pipeline**
- **NVENC 纹理注册缓存 —— NVENC Texture Registration Cache**
- **高通编解码器 2.0 —— Qualcomm Codec 2.0**
- **高精度时钟调度 —— WaitableTimerExW**
- **聚合防粘包传输 —— W.S.A Send**
- **单调硬件 PTS —— SurfaceFlinger**
- 以及更多，详见技术文档

## 📄 开源许可证与声明

- ReDisplay 遵循 [MIT](LICENSE) 开源协议。
  - 第三方组件遵循各自许可证，详见 [NOTICE.md](NOTICE.md)。
