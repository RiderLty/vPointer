# 虚拟光标 (vPointer)

在安卓设备上显示虚拟光标，通过 UDP/TCP 接收坐标控制信号，支持内置显示器和外接显示器（HDMI 等）。

## 监听端口

| 端口 | 协议 | 说明 |
|------|------|------|
| 6533 | UDP | 文本协议 |
| 6534 | UDP | 二进制协议 |
| 6535 | TCP | 旧协议（回退）：11B 光标 + 1B 屏幕方向 |
| 6536 | TCP | 新协议（优先）：11B 光标 + 完整状态帧（旋转 + 内/外屏信息） |

## TCP 协议（端口 6535，旧协议 / 回退）

### 连接

TCP 服务器监听 `0.0.0.0:6535`，支持多个客户端同时连接。连接由客户端主动发起，服务端被动 accept。

```
客户端                          服务端（安卓设备）
  |                                |
  |-------- TCP SYN ------------->|
  |<------- SYN-ACK --------------|
  |-------- ACK ----------------->|  连接建立
  |                                |
  |<------- 屏幕方向（1字节）------|  服务端立即发送当前屏幕方向
  |                                |
  |-------- 光标数据（11字节）---->|  客户端发送光标控制
  |-------- 光标数据（11字节）---->|
  |                                |
  |<------- 屏幕方向（1字节）------|  屏幕旋转时服务端主动推送
  |                                |
  |-------- FIN ----------------->|  任一端断开
```

### 屏幕方向回报（服务端 → 客户端）

连接建立时，服务端**立即**发送 1 字节的当前屏幕方向。之后屏幕方向发生变化时，服务端会**主动推送**新的方向值。

| 字节值 | 含义 |
|--------|------|
| `0x00` | 0°（竖屏正向） |
| `0x01` | 90°（横屏，顺时针） |
| `0x02` | 180°（竖屏倒置） |
| `0x03` | 270°（横屏，逆时针） |

客户端应当在连接后立即读取这 1 字节，后续随时准备接收方向变化通知。

### 光标控制数据（客户端 → 服务端）

每次发送 **11 字节**，格式如下：

```
偏移    长度    类型       说明
0       2       uint8[2]  Header，固定值 0x55 0xAA
2       4       int32     X 坐标（有符号，小端序）
6       4       int32     Y 坐标（有符号，小端序）
10      1       uint8     状态位
```

**Header（byte[0-1]）**

服务端校验这两个字节，不匹配的包会被丢弃。当 header 不同步时，服务端会逐字节滑动窗口重新同步，无需客户端额外处理。

**状态字节（byte[10]）位定义：**

| Bit | 名称 | 说明 |
|-----|------|------|
| 0   | show | 1=显示光标，0=隐藏光标 |
| 1   | down | 1=按下（光标缩小 0.95x），0=释放 |
| 2-7 | 保留 | 未使用 |

**字节序：小端序（Little-Endian）**，与 x86/ARM 原生一致。

### C 语言结构体定义

```c
#include <stdint.h>

// 网络传输的数据包（11字节）
typedef struct __attribute__((packed)) {
    uint8_t header[2];  // 固定值 {0x55, 0xAA}，用于同步和校验
    int32_t x;          // 光标 X 坐标
    int32_t y;          // 光标 Y 坐标
    union {
        uint8_t val;
        struct __attribute__((packed)) {
            uint8_t show : 1;  // bit0: 1=显示
            uint8_t down : 1;  // bit1: 1=按下
        } bit;
    } state;
} vpointer_packet_t;

// 屏幕方向响应（1字节）
typedef enum {
    VPOINTER_ROTATION_0   = 0x00,  // 竖屏正向
    VPOINTER_ROTATION_90  = 0x01,  // 横屏顺时针90°
    VPOINTER_ROTATION_180 = 0x02,  // 竖屏倒置
    VPOINTER_ROTATION_270 = 0x03,  // 横屏逆时针90°
} vpointer_rotation_t;
```

### 完整通信示例（C）

```c
#include <stdio.h>
#include <stdint.h>
#include <string.h>
#include <unistd.h>
#include <sys/socket.h>
#include <arpa/inet.h>

int main() {
    // 1. 连接
    int sock = socket(AF_INET, SOCK_STREAM, 0);
    struct sockaddr_in addr = {
        .sin_family = AF_INET,
        .sin_port = htons(6535),
        .sin_addr.s_addr = inet_addr("192.168.1.100")
    };
    connect(sock, (struct sockaddr*)&addr, sizeof(addr));

    // 2. 读取屏幕方向（连接后服务端立即发送）
    uint8_t orientation;
    recv(sock, &orientation, 1, 0);
    printf("屏幕方向: %d\n", orientation);

    // 3. 发送光标控制（11字节）
    uint8_t packet[11] = {0};
    packet[0] = 0x55;  // header 固定值
    packet[1] = 0xAA;
    // x = 100, 小端序
    packet[2] = 100; packet[3] = 0; packet[4] = 0; packet[5] = 0;
    // y = 200, 小端序
    packet[6] = 200; packet[7] = 0; packet[8] = 0; packet[9] = 0;
    // state: show=1, down=0
    packet[10] = 0x01;
    send(sock, packet, 11, 0);

    // 4. 发送按下
    packet[10] = 0x03;  // show=1, down=1
    send(sock, packet, 11, 0);

    // 5. 发送释放
    packet[10] = 0x01;  // show=1, down=0
    send(sock, packet, 11, 0);

    // 6. 隐藏光标
    packet[10] = 0x00;  // show=0, down=0
    send(sock, packet, 11, 0);

    close(sock);
    return 0;
}
```

### Python 示例

```python
import socket
import struct

sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
sock.connect(("192.168.1.100", 6535))

# 读取屏幕方向
orientation = sock.recv(1)[0]
print(f"屏幕方向: {orientation}")

# 发送光标控制：header(2) + x(int32) + y(int32) + state(uint8)
header = b'\x55\xAA'  # 固定值
x, y, show, down = 100, 200, 1, 0
state = (show & 1) | ((down & 1) << 1)
packet = header + struct.pack('<iiB', x, y, state)
sock.send(packet)

sock.close()
```

### 注意事项

- **Header 必须为 `0x55 0xAA`**，服务端会校验，不匹配的包被丢弃。header 不同步时服务端会自动逐字节滑动窗口重新同步。
- **坐标为绝对像素值**，相对于目标显示器的分辨率。外接屏与内置屏分辨率不同，坐标范围也不同。
- **光标位置有 4px 偏移**（解决触摸穿透问题），实际显示位置为 `(x+4, y+4)`。
- **屏幕方向推送是异步的**，客户端随时可能收到 1 字节的方向更新，需与光标数据流分开处理（可用 `select`/`poll` 或独立线程读取）。
- **连接断开**由任一端发起 FIN，服务端自动清理资源。发送失败时服务端会静默移除该客户端。

## 新协议（端口 6536，优先）

App 同时监听 6535（旧协议）与 6536（新协议），**开发板只建立一条连接**：

- 板子**优先连 6536**；连上后双向：
  - 板子 → App：11 字节光标包（与 6535 相同）；
  - App → 板子：完整状态帧（旋转 + 内置/外接分辨率 + 外接存在 + 目标屏），
    连接后立即发、显示/目标屏变化再发、每 2s 心跳（全量快照，幂等覆盖）。
- 6536 连不上（旧固件/旧服务）→ 板子**立即回退 6535**（旧协议：11B 光标 + 1B 方向）；
  两者都失败则 2s 后重新从 6536 开始。已连接链路断开后仍优先重试 6536。
- 板子**有外接屏时优先使用外接分辨率**作为映射输出（与光标目标屏无关）；没有外接才用内置屏。
- 板子收到 10s 没有新状态帧 → 分辨率覆盖回落到设备槽位配置。
- 只接受 USB 网卡上开发板的固定地址 `192.168.73.1`。

旧固件只会连 6535；新固件在新 App 上永远走 6536。后期可删除板子的 6535 旧协议分支。

### 帧格式

```
55 AA | len | cmd | data[len-1]
```

`len` = `cmd + data` 的字节数（1..64），多字节小端。

`cmd 0x01` = HOST_INFO v1，data 11 字节（全量快照）：

| 偏移 | 长度 | 内容 |
|------|------|------|
| 0 | 1 | 版本，固定 0x01 |
| 1 | 1 | flags：bit0 = 有外接屏，bit1 = 光标目标屏是外接 |
| 2 | 1 | rot：当前生效方向 0..3（0°/90°/180°/270°，与旧 6535 单字节同义） |
| 3 | 2 | 内置屏宽（u16 LE，当前生效方向） |
| 5 | 2 | 内置屏高 |
| 7 | 2 | 外接屏模式宽（无外接为 0；外接期间方向恒 0） |
| 9 | 2 | 外接屏模式高 |

内置屏在旋转 90°/270° 时交换宽高（6535 的 contain 在旋转之前执行，输出尺寸必须与截图内容同坐标系）；
外接屏取 `Display.Mode` 模式分辨率。

## UDP 协议

### 端口 6533（文本协议）

发送 ASCII 文本到设备 IP 的 6533 端口：

```
x,y,show,down,0\n
```

逗号分隔，5 个字段，最后一个字段未使用（填 0）。

### 端口 6534（二进制协议）

发送 9 字节 UDP 包到设备 IP 的 6534 端口，格式为 `vmouse_t` 结构体（小端序）：

```
偏移  长度  类型     说明
0     4     int32   X 坐标
4     4     int32   Y 坐标
8     1     uint8   状态位（bit0=show, bit1=down）
```

## 光标触摸穿透

外接显示器使用 `Presentation`（Dialog 子类）渲染光标。Dialog 的 DecorView 默认会消费触摸事件，即使设置了 `FLAG_NOT_TOUCHABLE`，在某些 ROM 上触摸仍会被拦截，导致外接屏上点击无响应。

**解决方案**：光标窗口相对坐标固定偏移 4px，内外屏一致、始终生效。偏移后触摸点落在光标窗口之外，直接穿透到下方应用，不影响触摸操作。

另有一个实验性「实心光标」开关（默认关闭，随应用持久化）：只切换窗口是否穿透触摸（`FLAG_NOT_TOUCHABLE`）和透明度（0.75 / 1），4px 偏移不变。开启后光标区域会接收触摸，但点击点仍落在窗口外，用于在部分设备/ROM 上验证穿透策略。

## 端口转发

将目标网卡（按「子网包含 `192.168.73.1`」识别，即本机 IP 与目标同网段）对端设备的 Web 配置页面转发到本机端口，供外部（如局域网内的 PC）访问。

### 使用场景

安卓设备通过以太网卡（按「子网包含 `192.168.73.1`」识别，即本机 IP 与目标同网段）连接到另一台设备（如树莓派等单板计算机），对端 IP 固定为 `192.168.73.1`，在其 80 端口提供 Web 配置页面。端口转发功能将安卓本机的某个端口映射到对端的 80 端口，外部设备只需访问 `http://<安卓设备IP>:8000` 即可打开对端的 Web 配置页面，无需直接连接对端设备的网络。

### 技术实现

Linux 上通常用 `socat` + `SO_BINDTODEVICE` 实现，但 `SO_BINDTODEVICE` 需要 root 权限，普通 Android 应用无法使用。本实现使用等价的非 root 方案：

- 先按「子网包含 `192.168.73.1`」在 `NetworkInterface` 枚举中识别目标网卡（本机 IP 与目标同网段，如本机 `192.168.73.2`），再通过 `ConnectivityManager` 找到同名的 `Network`，对上游 Socket 调用 `Network.bindSocket()`，强制流量走该网卡。
- 若该网卡仅作为裸网卡存在（未被系统登记为 Network），则回退到将 Socket 源地址绑定到该网卡的 IPv4 地址，Linux 内核依据源地址选择出口网卡。

### 架构

| 组件 | 说明 |
|------|------|
| `PortForwarder` | 转发引擎：本机 TCP Server 接收连接 → 上游 Socket 走目标网卡连接 `192.168.73.1:80` → 双向数据拷贝 |
| `PortForwardService` | 独立前台服务，管理 `PortForwarder` 生命周期，与 `PointerService` 解耦，可单独启停 |
| `PortForwardScreen` | Compose 设置界面，配置监听端口、查看转发状态 |

### 热插拔支持

- 目标网卡存在时正常转发。
- 目标网卡拔出时暂停上游连接（监听端口保留），等待网卡恢复。
- 目标网卡重新插入时自动恢复转发，无需手动重启。
- 检测机制：`NetworkCallback` + 2 秒轮询兜底。

### 默认配置

| 参数 | 默认值 | 说明 |
|------|--------|------|
| 监听端口 | `8000` | 本机对外暴露的端口 |
| 上游地址 | `192.168.73.1:80` | 目标网卡对端设备的 Web 服务 |

监听端口可在应用的"端口转发" Tab 中修改。

### 使用方式

1. 打开应用，切换到**端口转发** Tab。
2. 确认/修改监听端口（默认 8000），点击**启动转发**。
3. 在局域网内的其他设备上访问 `http://<安卓设备IP>:8000` 即可访问对端 Web 配置页面。

## DEBUG
使用logcat查看日志：adb logcat | grep -i "vpointer\|PointerService\|MainActivity\|PortForward"
