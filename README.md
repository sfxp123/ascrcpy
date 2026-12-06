# AScrcpy

[![License: Apache-2.0](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.3-purple.svg)](https://kotlinlang.org)
[![Jetpack Compose](https://img.shields.io/badge/Jetpack%20Compose-2026.03-4285F4.svg)](https://developer.android.com/jetpack/compose)

用一台 Android 设备镜像并控制另一台 Android 设备：不需要电脑，不需要 root，被控设备上也不留下任何安装。
AScrcpy 直连目标设备的 `adbd`，推送并启动投屏服务，用 `MediaCodec` 硬解 H.264，再把触摸、按键和
息屏等操作发回目标。

除了默认的 ADB 通道，本项目还提供两种网络传输：

- **UDP 直连**：使用 `scrcpy-py-ddlx` 服务端，UDP 传视频、TCP 传控制，适合可信局域网；
- **GameScrcpy（GSCP/1）**：使用 GameScrcpy 的 `gs-server`，视频与控制都走 UDP。

> 本仓库是 [Ernest-su/ascrcpy](https://github.com/Ernest-su/ascrcpy) 的 fork，在其基础上跟随更新的
> scrcpy server，并加入了投屏选项、悬浮遥控器以及上述 UDP / GSCP/1 传输。上游项目与引用清单见
> [来源与致谢](#来源引用与致谢)。

## 1.5 版本更新

- 新增 **GameScrcpy GSCP/1 传输**：UDP 握手、UDP 可靠控制流（ACK/SACK、重传）、视频分片重组、
  视频通道打开/关闭、心跳、触摸/按键/息屏全部走 UDP。
- 视频分片加入 **Reed-Solomon 纠错**：每个分组带校验片，丢失的数据片可以在本地恢复，不再因为
  丢一个 UDP 包就整帧丢弃。
- 每 200 ms 向服务端发送 **ReceiverReport**：上报帧数、字节数、延迟和丢片/恢复片数量，服务端据此
  自适应提高视频校验比例（最高 50%）并动态调整编码码率。
- 解码从网络接收线程拆分到独立协程，避免 MediaCodec 短暂阻塞造成 UDP 接收缓冲区溢出。
- 支持按短边限制分辨率、码率预设、投屏期间息屏，以及可拖动的悬浮遥控器。
- 投屏只影响编码输出，不修改被控端的物理分辨率与密度。

## 功能

- 连接方式：TCP ADB、Tailcat、Tailcat 无线配对、Android 11+ 无线调试（配对码或二维码）、USB Host，
  使用持久化 RSA 身份。
- 投屏传输：ADB（scrcpy-server 5.0.1）、UDP 直连（scrcpy-py-ddlx 3.3.4）、GameScrcpy GSCP/1
  （gs-server 2.3.0）。
- 投屏选项：分辨率按短边限制（原始、1080、720、540、480）、码率预设（1–32 Mbit/s）、投屏期间息屏。
- 通过 `MediaCodec` 低延迟解码 H.264 到 `SurfaceView`，支持单指/多指触摸、压力值与正确的坐标映射。
- 可拖动悬浮遥控器：拖离边缘展开完整面板，松手靠近左右边缘则收成小图标停靠；面板包含最小化、
  全屏、旋转和电源。
- 设备管理：Shell 命令、已安装应用（清空数据、停用、启用、卸载）、远程文件浏览与下载、确认后删除。
- 持久化连接历史；中英文界面，支持 Android 13 应用独立语言选择。

## 连接方式

| 方式 | 说明 |
|---|---|
| TCP ADB | `adb tcpip 5555` 后直连 `IP:5555`；明文传输，仅建议在可信网络使用 |
| Tailcat | 内置 Tailcat 0.7.0，通过 Tailscale 网络访问目标 |
| Tailcat 无线配对 | 输入临时配对端点和配对码，自动发现调试端口；已配对设备按 GUID 保存 |
| 无线调试 | Android 11+ 的“无线调试”，支持配对码或二维码 |
| USB Host | 控制端作为 USB Host 直连目标 |

## 传输模式

| 模式 | 服务端 | 传输 | 适用场景 |
|---|---|---|---|
| ADB（默认） | scrcpy-server 5.0.1 | ADB 隧道 | 兼容性最好，USB / 无线调试均可 |
| UDP 直连 | scrcpy-py-ddlx 3.3.4 | UDP 视频 + TCP 控制 | 可信局域网，追求低延迟 |
| GameScrcpy | gs-server 2.3.0 | UDP 视频 + UDP 可靠控制 | 有丢包的无线网络，依赖 FEC 与码率自适应 |

GameScrcpy 模式会先通过 ADB 启动 `gs-server` 并传入一次性 token，随后视频、控制、输入全部走 UDP。
网络丢包时客户端用 Reed-Solomon 校验片恢复，无法恢复才请求关键帧；ReceiverReport 让服务端提高
校验比例并降低码率。

## 环境要求

- **控制端**：Android 8.0（API 26）及以上。
- **被控端**：可访问的 ADB 端点——`adb tcpip 5555`、Tailcat、无线调试或 USB Host。
- legacy TCP ADB 是明文传输，请只在可信网络使用。

## 使用

1. 在控制端安装 AScrcpy。
2. 选择连接方式并连接。无线配对时输入临时配对端点和配对码，应用会自动发现并连接调试端口；
   已配对设备按 GUID 保存，无需新配对码即可重连。
3. 选择传输模式（ADB / UDP 直连 / GameScrcpy），设置分辨率与码率，点击 **开始镜像**。
4. 在预览画面上触摸操作，用悬浮遥控器发送导航键、旋转与电源。长按停靠图标可在全屏预览与主界面
   之间切换。
5. 需要 Shell、应用或文件操作时，从主界面进入 **设备管理**。

投屏选项在开始投屏时生效；修改后停止并重新开始投屏即可应用。

## 构建与发布

```shell
./gradlew :scrcpy:testDebugUnitTest :app:testDebugUnitTest :app:assembleDebug
```

需要 JDK 17。安装到已连接设备：

```shell
android run --device=<serial> --activity=ernest.ascrcpy.MainActivity \
  --apks=app/build/outputs/apk/debug/app-debug.apk
```

instrumentation 测试需要真机，不进入 CI：

```shell
./gradlew :app:connectedDebugAndroidTest
```

版本号遵循 `MAJOR.MINOR.PATCH`，`versionCode = MAJOR*10000 + MINOR*100 + PATCH`。本地构建默认为
`1.5`（10500）。CI 构建 debug APK 并缓存 debug keystore，使各次构建签名一致，可直接覆盖安装。

正式发布需要 [docs/releasing.md](docs/releasing.md) 中所述的四个签名 secrets；推送 `vX.Y` 或
`vX.Y.Z` tag，GitHub Actions 会自动构建已签名 APK 并发布 GitHub Release。

## 模块

| 模块 | 内容 |
|---|---|
| `app` | Compose 控制端界面、Android 生命周期、assets、依赖装配 |
| `adb` | 外部 ADB Host 库（见下）；其公开 API 不暴露 TCP 实现 |
| `scrcpy` | scrcpy server 生命周期、串流协议、GSCP/1 客户端、`MediaCodec` 解码、控制消息 |

允许的依赖方向为 `app -> scrcpy -> adb`，此外 `app -> adb` 用于直连和诊断。所有项目自有包均以
`ernest.ascrcpy` 开头。

## 来源、引用与致谢

本项目的实现建立在这些上游项目之上。内置二进制按各自许可证原样分发；校验和、许可证全文与对应
源码链接见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

| 项目 | 本项目使用的内容 | 许可证 |
|---|---|---|
| [Ernest-su/ascrcpy](https://github.com/Ernest-su/ascrcpy) | 本仓库 fork 的原 Android 控制端 | Apache-2.0 |
| [Genymobile/scrcpy](https://github.com/Genymobile/scrcpy) | 未经修改的 `scrcpy-server` 5.0.1，以及 scrcpy 设备端通信协议 | Apache-2.0 |
| [NuoRan/GameScrcpy](https://github.com/NuoRan/GameScrcpy) | 未经修改的 `gs-server` 2.3.0；GSCP/1 协议规范与测试向量；`ReedSolomon.java` 的 Kotlin 移植 | Apache-2.0 |
| scrcpy-py-ddlx（基于 [Genymobile/scrcpy](https://github.com/Genymobile/scrcpy) 3.3.4） | 由该 UDP fork 重新构建的服务端，UDP 数据报限制为 1200 字节，并加入接收端反馈的码率自适应 | Apache-2.0 |
| [Ernest-su/adb](https://github.com/Ernest-su/adb) | 可复用的 ADB Host 库（同时发布在 JitPack） | Apache-2.0 |
| [tailscale/tailcat](https://github.com/tailscale/tailcat) | Tailcat 0.7.0 的 ARM64/ARMv7/x86_64 二进制，用于 Tailcat 连接模式 | BSD-3-Clause |
| [zxing/zxing](https://github.com/zxing/zxing) | 无线调试配对用的二维码生成 | Apache-2.0 |
| [AndroidX / Compose / Material 3](https://developer.android.com/jetpack/compose) | 界面框架与运行时 | Apache-2.0 |
| [WeUI](https://github.com/Tencent/weui) | 悬浮遥控器的视觉语言（仅设计参考，不含其源码或资源） | 其自有许可证 |

### 复用范围

- **scrcpy**：只重分发未经修改的 server 二进制，并使用其设备端通信协议。控制端的 ADB Host、串流与
  控制处理、`MediaCodec` 解码、界面，以及 UDP / GSCP/1 客户端均为本项目独立实现，不包含 scrcpy
  客户端源码。
- **scrcpy-py-ddlx**：只重分发由其 fork 源码重新构建的 server；本地改动为 `MAX_PACKET_SIZE` 限制
  为 1200 字节，以及接收端反馈的码率/关键帧控制。
- **GameScrcpy**：只重分发未经修改的 `gs-server` 2.3.0。GSCP/1 客户端、UDP 可靠控制流、视频分片
  重组与 ReceiverReport 均按该项目的 `protocol/SPEC.md` 与测试向量独立实现；
  `scrcpy/src/main/java/ernest/ascrcpy/scrcpy/ReedSolomon.kt` 是
  `android/protocol/src/main/java/com/gamescrcpy/protocol/ReedSolomon.java` 的 Kotlin 移植，
  遵循 Apache-2.0。
- **scrcpy-py-ddlx 与 GameScrcpy 的源码归属**：两者的协议、服务端源码与许可证归各自作者所有；
  本项目不主张这些上游代码的所有权。

## 已知限制

- 尚未实现音频、剪贴板、HID 输入与录制。
- 没有前台服务，会话在后台或界面重建后不保证存活。
- ADB 模式通过隧道传输，没有流控；网络或解码卡顿后缓冲帧会被快速播放，看起来像快进。
- UDP / GameScrcpy 模式在丢包严重时仍可能出现花屏；FEC 与码率自适应只能缓解，建议使用 5 GHz
  Wi-Fi，并避免目标设备高温降频。

## 许可证

Copyright 2026 Ernest-su and AScrcpy contributors。基于 Apache License 2.0 发布，详见
[LICENSE](LICENSE) 与 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
