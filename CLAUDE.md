# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## 项目概述

Android 应用（Kotlin + Jetpack Compose，单模块 `:app`），在安卓设备上显示虚拟光标，通过 UDP/TCP 接收坐标信号控制，支持内置显示器（WindowManager 覆盖层）和外接显示器（Presentation）。附带网卡 TCP 端口转发功能（按 IP 子网识别目标网卡）。完整协议文档见 `README.md`（端口 6533/6534/6535 与端口转发）。

## 构建与调试命令

```bash
./gradlew assembleDebug       # 构建 debug APK
./gradlew installDebug        # 安装到已连接设备
./gradlew assembleRelease     # 构建 release（需要签名配置，见下）
./gradlew test                # 运行本地单元测试（目前仅一个示例测试）
```

- Release 签名：`app/build.gradle.kts` 引用 `app/release-key.jks`（gitignored，仓库中不存在），密码来自环境变量 `KEYSTORE_PASSWORD`、`KEY_ALIAS`、`KEY_PASSWORD`。本地无 keystore 时 `assembleRelease` 会失败——日常用 `assembleDebug`。
- CI（`.github/workflows/build.yml`）：push `v*` tag 触发，从 secret `ANDROID_KEYSTORE_BASE64` 还原 keystore，在 Docker 镜像 `riderlty/vpoint-builder` 内执行 `gradle assembleRelease` 并发布 Release。
- 构建环境：Gradle 8.13、AGP 8.12.2、Kotlin 2.0.21、JDK 17、compileSdk 36 / minSdk 24 / Java 11。`cmd.sh` / `Dockerfile-builder` 记录手动搭建构建环境与 Docker 构建的步骤。
- 调试日志：`adb logcat | grep -i "vpointer\|PointerService\|MainActivity\|PortForward\|DisplayManagerHelper"`（`DisplayManagerHelper` 的 `Skip non-physical display` 日志可用于排查外接屏被过滤的原因）。
- 协议手动测试：`python3 test_tcp.py <设备IP>`（TCP 6535）、`python3 test_udp.py <设备IP>`（UDP 6534）。需真机/模拟器在局域网内，发送坐标并观察光标。

## 架构

### 两个互相独立的前台服务

`PointerService`（虚拟光标）与 `PortForwardService`（端口转发）完全解耦，可单独启停。二者都是 `foregroundServiceType="specialUse"`，通过**包名限定（`setPackage(packageName)`）的隐式广播**把状态回传给 `MainActivity`——`MainActivity` 注册两个 BroadcastReceiver（`statusReceiver` / `forwardReceiver`）监听 `ACTION_STATUS` / `ACTION_FORWARD_STATUS`。新增服务状态上报应沿用这一模式。

### PointerService（`PointerService.kt`，核心）

onCreate 时一次性绑定 UDP 6533、UDP 6534、TCP 6535 三个端口，任一失败全部回滚并 `stopSelf()`（端口冲突是常见启动失败原因）。三个接收器使用跟随服务生命周期取消的 IO 协程收包、解析，再 `Handler(mainLooper).post { handlePointer(x, y, show, down) }` 切回主线程驱动渲染器。

- **协议**：6533 文本 `x,y,show,down,0\n`；6534 二进制 `vmouse_t` 9 字节小端（int32 x + int32 y + uint8 state，bit0=show，bit1=down）。TCP 有两条并列协议，**板子只连其中一条**：6535 旧协议（11B 光标 + 连接后立即回 1 字节方向，旋转时推送，`down` 期间 1Hz 节流）；6536 新协议（同样 11B 光标，回完整状态帧：旋转 + 内/外屏分辨率 + 目标屏）。板子**优先连 6536**，连不上立即回退 6535；两者都失败则 2s 后重新从 6536 开始，已连接链路断开后仍优先 6536。6535/6536 的光标解析共用 `handleCursorStream()`。
- **旋转检测刻意不用传感器**：方向上报靠 `startDisplayListener()` 里 `DisplayManager.DisplayListener.onDisplayChanged`（旋转会改 default display 的 rotation 属性）。勿改回 `OrientationEventListener`——它会持续占用加速度计（实测 5Hz、服务常驻期间全天开启）并每 200ms 唤醒 CPU 做 `getDeviceRotation()`，是显著的常驻耗电。
- **`handlePointer` 有坐标/按下去重**（`lastX/lastY/lastDown`，`removeExistingPointer()` 里重置）：坐标或按下状态未变时跳过 `setPosition`/`setScale`（binder IPC）。新增路径注意保持去重语义，否则高频重复发包会引入不必要的系统调用。
- **坐标是绝对像素值**，相对目标显示器分辨率；渲染器只做位移，不做坐标系换算。
- **新协议（TCP 6536，优先）**：开发板优先连 6536；连上后双向：板子发 11B 光标包，
  App 回 `[55 AA][len][cmd][data]` 完整状态帧（cmd 0x01：ver、flags、rot、内置/外接分辨率；
  内置屏按当前生效方向给出，外接屏为模式分辨率）。连接后立即发、显示/目标屏变化再发、
  每 2s 心跳；板端据此更新旋转；有外接屏时用外接分辨率临时覆盖槽位的「外接屏幕分辨率」，没有外接屏时不做任何修改（内置分辨率仅信息，不参与映射），
  10s 无心跳回落设备配置。6536 连不上时板子回退 6535 旧协议（1 字节方向）；
  旧固件只会连 6535，任意新旧组合互不影响。端口绑定/监听失败只影响对应协议，
  不影响光标服务；端口转发监听需避开 6533/6534/6535/6536。

### 渲染器抽象（PointerService 内部）

`PointerRenderer` 接口有两个实现，**这是本仓库最需要小心的地方**：

- `OverlayRenderer`：内置屏用 `WindowManager` 的 `TYPE_APPLICATION_OVERLAY` 覆盖层。
- `PresentationRenderer`：外接屏**必须**用 `Presentation`。普通应用无法把覆盖层窗口加到副屏（系统会静默重定位回内置屏）。且窗口必须设为 WRAP_CONTENT、跟随坐标移动（`window.attributes.x/y`），不能全屏——全屏 Presentation 即使带 `FLAG_NOT_TOUCHABLE` 也会在部分 ROM 上拦截外接屏触摸。光标窗口相对坐标**固定偏移 4px**（`CURSOR_OFFSET_PX`，内外屏一致、始终生效），使触摸点落在窗口之外实现穿透。按显示器 DPI 密度缩放（`densityScaleFor`）保持物理大小一致。

另有一个实心光标开关（`CursorIconStore` 持久化，**默认开启**）：只影响窗口是否带 `FLAG_NOT_TOUCHABLE` 与 alpha（0.75↔1），**不改动 4px 偏移**。运行中切换走 `ACTION_UPDATE_SOLID_CURSOR` 热更新；修改渲染逻辑时两个实现都要同步。

修改渲染逻辑时，两个实现必须同步改动，且保留上述注释里记录的平台陷阱。

### 多网卡路由（PointerService）

`findLocalAddressFor(remote)` 遍历本机网卡，按子网匹配远端 IP，把每个 UDP 客户端缓存到 `clients`（含其本地网卡 IP）。回发屏幕方向时，用**绑定到对应网卡的发送 socket**（`sendSockets` 缓存）发包，避免默认路由走错网卡。`sendDeviceOrientation` 同时向 UDP clients 和 TCP clients（`OutputStream` 集合）发方向字节。

### 端口转发（`PortForwardService.kt` + `PortForwarder.kt`）

非 root 实现 socat `so-bindtodevice` 的等价方案：监听端口 `8000`（UI 可改，范围 1024~65535）→ 转发到 `192.168.73.1:80`。目标网卡按「子网包含 `192.168.73.1`」在 `NetworkInterface` 枚举中识别（本机 IP 与目标同网段，如本机 `192.168.73.2`；Android 6+ 无法可靠读网卡 MAC，故不用 MAC）；找到后用 `ConnectivityManager` 匹配同名 `Network` 并 `Network.bindSocket()` 强制走该网卡，无 Network 时回退绑定该网卡的 IPv4 源地址。网卡热插拔由 `NetworkCallback` + 2 秒轮询兜底感知：拔出只暂停上游（监听端口保留），重插自动恢复。需要 `ACCESS_NETWORK_STATE`，缺失时回退到 NetworkInterface 枚举（有降级逻辑，勿破坏）。

### 显示器枚举（`DisplayManagerHelper.kt`）

包装 `DisplayManager`，产出 `DisplayInfo`（含 `isInternal` 判断：`displayId == Display.DEFAULT_DISPLAY`），只保留内置屏和带 `FLAG_PRESENTATION` 且通过物理屏判定（`isPhysicalDisplay()`）的屏。物理屏判定分三层：① API 31+ `getDeviceProductInfo()` **非 null 即物理屏，但 null 不等于虚拟屏**（实测 TB322FC 的 HDMI 物理屏该字段为 null，只能正向使用）；② 反射 `Display.getType()`（非公开 SDK API，编译不可用、运行时属 unsupported 灰名单可反射），`TYPE_VIRTUAL`/`TYPE_OVERLAY` 判为虚拟屏；③ 反射被拦截时用公开 API 兜底：虚拟屏恒只有 1 个显示模式，物理屏通常有多个。另一个陷阱：系统录屏的私有虚拟屏不进 `getDisplays()` 但 `DisplayListener.onDisplayAdded` 照常回调，故外接屏判定必须走本枚举复查，不能只看回调 displayId。`MainActivity` 和 `PointerService` 各持有一份实例。`MainActivity` 用它列显示器、选目标显示器（`EXTRA_DISPLAY_ID` 传给服务）；目标显示器被拔出时 `PointerService` 通过 `DisplayListener` 回退到内置屏。外接屏接入期间方向恒发 0，全部断开后立即上报真实旋转（判定同源：`hasExternalDisplay()`）。

### 其他

- `UdpReceiver.kt` 是**遗留死代码**（无任何引用），别和 PointerService 里的 `startUdpReceiver()` 私有方法混淆。
- UI 全部 Jetpack Compose（Material3），两个 Tab 页 `DisplaySelectScreen` / `PortForwardScreen`，状态经回调向上提升到 `MainActivity` 的 Compose state。
- 权限：`INTERNET`、`ACCESS_NETWORK_STATE`、`SYSTEM_ALERT_WINDOW`（启动光标服务前需动态申请）、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_SPECIAL_USE`。
