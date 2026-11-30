package com.gtm.vpointer

import android.animation.ObjectAnimator
import android.app.Presentation
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

class PointerService : Service() {

    companion object {
        const val ACTION_STATUS = "com.gtm.vpointer.SERVICE_STATUS"
        const val EXTRA_STATUS = "status"
        const val EXTRA_MESSAGE = "message"
        const val STATUS_RUNNING = "running"
        const val STATUS_ERROR = "error"
        const val STATUS_STOPPED = "stopped"

        // 服务运行期间切换光标图标时，MainActivity 以此 action 启动服务做热更新
        const val ACTION_UPDATE_CURSOR_ICON = "com.gtm.vpointer.UPDATE_CURSOR_ICON"

        // 服务运行期间切换实验性实心光标模式（关闭触摸穿透 + 不透明）的热更新 action
        const val ACTION_UPDATE_SOLID_CURSOR = "com.gtm.vpointer.UPDATE_SOLID_CURSOR"
        const val EXTRA_SOLID_CURSOR = "solid_cursor"

        // 光标窗口相对坐标的固定偏移，内外屏一致、始终生效：
        // 触摸点落在光标窗口之外，点击才能穿透到下方应用
        // （部分 ROM 上 Presentation 的 DecorView 不认 FLAG_NOT_TOUCHABLE）。
        private const val CURSOR_OFFSET_PX = 4

        // TCP header 同步状态机
        private const val TCP_STATE_SYNC = 0      // 等待 0x55
        private const val TCP_STATE_HEADER = 1    // 已收到 0x55，等待 0xAA
        private const val TCP_STATE_BODY = 2      // header 完成，读取 9 字节 body

        // 光标/状态链路（App 同时监听 6535 与 6536，板子只连一条）：
        //   6536（新）：板子发 11B 光标包，App 回 [55 AA][len][cmd][data] 完整状态
        //              （旋转 + 内置/外接分辨率 + 目标屏），连接后立即发、变化再发、2s 心跳。
        //   6535（旧）：板子发同样的 11B 光标包，App 回 1 字节方向。
        // 板子优先连 6536，连不上才回退 6535；旧固件只会连 6535，互不影响。
        private const val HOST_INFO_PORT = 6536
        private const val HOST_INFO_BOARD_IP = "192.168.73.1" // Pico 在 USB 网卡上的固定地址
        private const val HOST_INFO_CMD = 0x01
        private const val HOST_INFO_VER = 0x01
        private const val HOST_INFO_HEARTBEAT_MS = 2000L
    }

    // 抽象出渲染器：内置屏用 WindowManager 覆盖层，外接屏用 Presentation
    private var renderer: PointerRenderer? = null

    private var isShow = false

    // 实心光标：只影响两件事——是否带 FLAG_NOT_TOUCHABLE、透明度 0.75/1。
    // 4px 窗口偏移与开关无关，内外屏始终保留。默认开启，持久化在 CursorIconStore。
    private var solidCursor = true

    // 延迟到 onCreate 创建，失败时可回滚
    private var socket: DatagramSocket? = null
    private var socket6534: DatagramSocket? = null
    private var serverSocket: ServerSocket? = null
    // 宿主显示信息通道（可选附加连接）：绑定失败只禁用该功能，不影响光标服务。
    private var hostInfoServerSocket: ServerSocket? = null
    private var hostInfoServerStarted = false
    private data class HostInfoClient(val socket: Socket, val out: OutputStream)
    private val hostInfoClients = ConcurrentHashMap.newKeySet<HostInfoClient>()
    // 最近一次打印的帧描述（只在内容变化时打 logcat，避免 2s 心跳刷屏）
    private var lastHostInfoLog: String? = null
    // 三个端口是否全部绑定成功。绑定失败时 onCreate 已广播 ERROR 并 stopSelf，
    // 但系统仍会回调 onStartCommand/onDestroy，据此避免覆盖错误状态。
    private var portsBound = false
    // 接收协程是否已启动。onStartCommand 可被多次调用（重复 startService 或
    // 快速双击），不加保护会为同一组 socket 反复启动多个接收循环，导致重复处理。
    private var receiversStarted = false

    // 记录 UDP 客户端及其所在的本地网卡 IP，发包时绑定到该网卡
    private data class ClientInfo(val remoteAddr: InetAddress, val remotePort: Int, val localAddr: InetAddress?)
    // 这些集合在多个接收/发送协程之间共享（add 与 forEach/remove 并发），
    // 使用线程安全的并发集合，避免 ConcurrentModificationException 与数据竞争。
    private val clients = ConcurrentHashMap.newKeySet<ClientInfo>()
    // 按本地 IP 缓存的发送 socket，避免每次创建
    private val sendSockets = ConcurrentHashMap<InetAddress, DatagramSocket>()
    private val tcpClients = ConcurrentHashMap.newKeySet<OutputStream>()
    private var lastRotation = -1
    // 外接显示器接入期间方向恒为 0：光标显示在外接屏上，手机自身旋转不影响坐标，
    // 上报真实旋转反而会让控制端坐标系错乱。与 DisplaySelectScreen 的显示器枚举
    // 同源（DisplayManagerHelper.getAllDisplays，已排除录屏等创建的虚拟显示器，
    // 存在 isInternal=false 即认为接入）。
    // 网络协程也会读该标记，用 @Volatile 保证可见性。
    @Volatile
    private var externalDisplayConnected = false
    // 按下状态方向上报节流：每个指针事件最高 250Hz，限制为 1Hz 避免冗余回发
    private var lastDownOrientationSendMs = 0L

    // 所有网络协程跟随服务生命周期，避免服务停止后 GlobalScope 继续存活。
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // handlePointer 去重：坐标/按下状态未变化时跳过窗口更新（binder IPC），
    // 控制端重复发包（可达 250Hz）时避免每包都调用 updateViewLayout。
    // 渲染器重建时需在 removeExistingPointer() 中重置，否则会跳过首次 setPosition。
    private var lastX = Int.MIN_VALUE
    private var lastY = Int.MIN_VALUE
    private var lastDown = -1

    @Volatile
    private var targetDisplayId = Display.DEFAULT_DISPLAY
    private lateinit var displayManagerHelper: DisplayManagerHelper
    private var displayListener: DisplayManager.DisplayListener? = null

    /**
     * 通过远端 IP 反查应该使用的本地网卡 IP。
     * 遍历本机所有网络接口，找到子网匹配（远端 IP 在该接口的子网内）的接口，
     * 返回其本地 IP。发送时绑定到该 IP 即可强制走对应网卡。
     */
    private fun findLocalAddressFor(remote: InetAddress): InetAddress? {
        try {
            val remoteBytes = remote.address
            val remoteStr = remote.hostAddress
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) {
                    val localAddr = ia.address ?: continue
                    // 只匹配同类型（IPv4 对 IPv4）
                    if (localAddr.javaClass != remote.javaClass) continue
                    val prefix = ia.networkPrefixLength.toInt()
                    val localBytes = localAddr.address
                    if (prefix !in 0..(localBytes.size * 8)) continue
                    if (localBytes.size != remoteBytes.size) continue
                    // 按 prefix length 计算掩码，比较网络部分
                    val fullBytes = prefix / 8
                    val remainBits = prefix % 8
                    var match = true
                    for (i in 0 until fullBytes) {
                        if (localBytes[i] != remoteBytes[i]) { match = false; break }
                    }
                    if (match && remainBits > 0 && fullBytes < localBytes.size) {
                        val mask = (0xFF shl (8 - remainBits)) and 0xFF
                        if ((localBytes[fullBytes].toInt() and mask) != (remoteBytes[fullBytes].toInt() and mask)) {
                            match = false
                        }
                    }
                    if (match) {
                        android.util.Log.d("PointerService", "findLocalAddressFor $remoteStr → matched interface=${ni.name} localAddr=${localAddr.hostAddress}/$prefix")
                        return localAddr
                    }
                }
            }
            android.util.Log.w("PointerService", "findLocalAddressFor $remoteStr → no matching interface found, will use default route")
        } catch (e: Exception) {
            android.util.Log.w("PointerService", "findLocalAddressFor error", e)
        }
        return null
    }

    override fun onCreate() {
        super.onCreate()
        displayManagerHelper = DisplayManagerHelper(this)
        solidCursor = CursorIconStore(this).isSolidCursorEnabled()

        // 前台服务通知，防止系统杀掉
        val nm = getSystemService(android.app.NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = android.app.NotificationChannel(
                "vpointer_service", "vPointer 服务",
                android.app.NotificationManager.IMPORTANCE_LOW
            ).apply { description = "虚拟光标后台服务" }
            nm.createNotificationChannel(channel)
        }
        @Suppress("DEPRECATION")
        val notificationBuilder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            android.app.Notification.Builder(this, "vpointer_service")
        } else {
            android.app.Notification.Builder(this)
        }
        val notification = notificationBuilder
            .setContentTitle("vPointer")
            .setContentText("虚拟光标运行中")
            .setSmallIcon(R.drawable.pointer_arrow)
            .setOngoing(true)
            .build()
        startForeground(1, notification)

        // 尝试绑定三个端口，任意一个失败则全部回滚
        try {
            // reuseAddress 必须在 bind 前设置。TCP 6535 关闭后若存在 TIME_WAIT
            // 连接，快速重启会报 "Address already in use"，设置后允许立即复用端口。
            socket = DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(6533))
            }
            socket6534 = DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(6534))
            }
            serverSocket = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(6535))
            }
        } catch (e: Exception) {
            android.util.Log.e("PointerService", "Port binding failed, rolling back", e)
            socket?.close(); socket = null
            socket6534?.close(); socket6534 = null
            serverSocket?.close(); serverSocket = null
            sendStatusBroadcast(STATUS_ERROR, "端口绑定失败: ${e.message}")
            stopSelf()
            return
        }
        android.util.Log.d("PointerService", "All ports bound: 6533/6534/6535")
        portsBound = true

        // 宿主显示信息（可选附加连接，App → 板）：best-effort，失败只禁用该功能，
        // 绝不回滚上面的核心端口。板子在 6536 连上来后立即收到一帧真实分辨率。
        try {
            hostInfoServerSocket = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(HOST_INFO_PORT))
            }
            android.util.Log.d("PointerService", "Host info port bound: $HOST_INFO_PORT")
        } catch (e: Exception) {
            android.util.Log.w("PointerService",
                "Host info port $HOST_INFO_PORT bind failed (feature disabled)", e)
            hostInfoServerSocket = null
        }
    }

    private fun sendStatusBroadcast(status: String, message: String) {
        android.util.Log.d("PointerService", "Status: $status - $message")
        val intent = Intent(ACTION_STATUS).apply {
            putExtra(EXTRA_STATUS, status)
            putExtra(EXTRA_MESSAGE, message)
            setPackage(packageName)
        }
        sendBroadcast(intent)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // onCreate 端口绑定失败时已广播 ERROR 并 stopSelf，但系统仍会回调本方法；
        // 此时直接返回，避免启动半初始化状态的接收器并广播 RUNNING 覆盖错误状态。
        if (!portsBound) {
            android.util.Log.e("PointerService", "onStartCommand: ports not bound, aborting")
            return START_NOT_STICKY
        }

        // 光标图标热更新：仅刷新图片，不重建窗口、不触碰接收器
        if (intent?.action == ACTION_UPDATE_CURSOR_ICON) {
            renderer?.refreshIcon()
            return START_STICKY
        }

        // 实心光标模式热更新：只改窗口 flags / 透明度 / 偏移，不重建窗口
        if (intent?.action == ACTION_UPDATE_SOLID_CURSOR) {
            solidCursor = intent.getBooleanExtra(EXTRA_SOLID_CURSOR, solidCursor)
            android.util.Log.d("PointerService", "ACTION_UPDATE_SOLID_CURSOR solid=$solidCursor")
            renderer?.setSolidCursor(solidCursor)
            return START_STICKY
        }

        val displayId = intent?.getIntExtra(MainActivity.EXTRA_DISPLAY_ID, Display.DEFAULT_DISPLAY)
            ?: Display.DEFAULT_DISPLAY
        // 启动参数显式携带模式时以它为准；否则沿用 onCreate 读到的持久化设置
        if (intent != null && intent.hasExtra(EXTRA_SOLID_CURSOR)) {
            solidCursor = intent.getBooleanExtra(EXTRA_SOLID_CURSOR, solidCursor)
        }
        android.util.Log.d("PointerService", "onStartCommand called with displayId: $displayId")

        // 如果显示器 ID 变化，重新创建窗口
        if (displayId != targetDisplayId) {
            android.util.Log.d("PointerService", "Display changed from $targetDisplayId to $displayId, recreating pointer")
            removeExistingPointer()
            targetDisplayId = displayId
            createFloatingPointer()
            // 目标屏变化会改变映射输出分辨率，立即通知板子
            sendHostInfoToAll()
        } else if (renderer == null) {
            android.util.Log.d("PointerService", "renderer is null, creating new one")
            createFloatingPointer()
        }

        // 只启动一次：onStartCommand 可能被重复调用，重复启动会在同一 socket 上
        // 挂多个 receive 循环，导致每个数据包被处理多次。
        if (!receiversStarted) {
            receiversStarted = true
            startUdpReceiver()
            startBinaryUdpReceiver()
            startTcpServer()
            startHostInfoServer()
            startDisplayListener()
        }

        val hostInfoSuffix = if (hostInfoServerSocket != null) "/6536" else ""
        sendStatusBroadcast(STATUS_RUNNING, "服务运行中 (6533/6534/6535$hostInfoSuffix)")
        android.util.Log.d("PointerService", "onStartCommand completed, returning START_STICKY")
        return START_STICKY
    }

    private fun createFloatingPointer() {
        android.util.Log.d("PointerService", "createFloatingPointer called, targetDisplayId: $targetDisplayId")
        val display = displayManagerHelper.getDisplayById(targetDisplayId)
        android.util.Log.d("PointerService", "Display found: ${display?.displayId}, name: ${display?.name}")

        // 目标显示器不存在，回退到内置屏覆盖层
        if (display == null) {
            android.util.Log.w("PointerService", "Target display not found, falling back to DEFAULT_DISPLAY")
            targetDisplayId = Display.DEFAULT_DISPLAY
            renderer = OverlayRenderer(this)
            isShow = false
            return
        }

        // 内置屏：用 WindowManager 覆盖层（已验证可用）。
        // 外接屏：普通应用无法把覆盖层窗口加到副屏（系统会静默重定位回内置屏），
        //         必须使用 Presentation 才能在指定 Display 上绘制。
        renderer = if (display.displayId == Display.DEFAULT_DISPLAY) {
            android.util.Log.d("PointerService", "Using OverlayRenderer for default display")
            OverlayRenderer(this)
        } else {
            android.util.Log.d("PointerService", "Using PresentationRenderer for display ${display.displayId}")
            PresentationRenderer(this, display)
        }
        isShow = false
    }

    private fun removeExistingPointer() {
        renderer?.destroy()
        renderer = null
        isShow = false
        // 重置去重状态，避免重建后的渲染器沿用旧坐标而跳过首次 setPosition
        lastX = Int.MIN_VALUE
        lastY = Int.MIN_VALUE
        lastDown = -1
    }

    private fun startDisplayListener() {
        if (displayListener != null) return
        // 记录当前屏幕方向，仅真实变化时上报，避免注册后首次属性变化误发
        lastRotation = getDeviceRotation()
        // 服务启动时外接屏可能已接入，先做一次初始判定
        externalDisplayConnected = hasExternalDisplay()
        displayListener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {
                // 不能只看 displayId 是否非默认屏：系统录屏等创建的私有虚拟显示器
                // 枚举不到（getDisplays 不返回）但本回调照常触发，会误判为外接屏。
                // 必须重新枚举复查（hasExternalDisplay 已过滤掉虚拟显示器）。
                if (!externalDisplayConnected && hasExternalDisplay()) {
                    // 外接屏接入：立即发送方向 0，之后只要外接屏还在就恒发 0
                    externalDisplayConnected = true
                    android.util.Log.d("PointerService", "External display connected, orientation forced to 0")
                    sendDeviceOrientation(Surface.ROTATION_0)
                }
                // 外接屏接入/分辨率变化 -> 立即把显示信息同步给板子
                sendHostInfoToAll()
            }

            override fun onDisplayRemoved(displayId: Int) {
                // 如果目标显示器被移除，回退到主屏幕
                if (displayId == targetDisplayId) {
                    Handler(Looper.getMainLooper()).post {
                        removeExistingPointer()
                        targetDisplayId = Display.DEFAULT_DISPLAY
                        createFloatingPointer()
                        sendHostInfoToAll()
                    }
                }
                // 重新枚举判定（可能与内置屏并存多个外接屏，最后一个拔出才算断开；
                // 虚拟显示器被销毁也会走到这里，但 externalDisplayConnected 为 false 时无动作）
                if (externalDisplayConnected && !hasExternalDisplay()) {
                    // 外接屏全部断开：立即读手机当前真实旋转并发送，不等下次旋转变化
                    externalDisplayConnected = false
                    val rotation = getDeviceRotation()
                    android.util.Log.d("PointerService", "External displays all removed, reporting real rotation=$rotation")
                    sendDeviceOrientation(rotation)
                }
                sendHostInfoToAll()
            }

            override fun onDisplayChanged(displayId: Int) {
                // 旋转会改变 default display 的 rotation 属性并触发本回调。
                // 原先用 OrientationEventListener（加速度计）检测旋转，服务常驻期间
                // 持续占用加速计并以 5Hz 唤醒 CPU，即使设备静止、无客户端；
                // DisplayManager 只在属性真正变化时回调，零传感器耗电。
                if (displayId == Display.DEFAULT_DISPLAY) {
                    val rotation = getDeviceRotation()
                    if (rotation != lastRotation) {
                        lastRotation = rotation
                        // 外接屏接入期间不跟随手机旋转上报（方向恒为 0）
                        if (!externalDisplayConnected) {
                            sendDeviceOrientation(rotation)
                        }
                    }
                }
                // 外接屏模式/分辨率变化也会走到这里
                sendHostInfoToAll()
            }
        }
        val displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        displayManager.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
    }

    private fun startUdpReceiver() {
        val sock = socket ?: return
        serviceScope.launch {
            val buffer = ByteArray(1024)
            while (true) {
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    sock.receive(packet)
                    val localAddr = findLocalAddressFor(packet.address)
                    clients.add(ClientInfo(packet.address, packet.port, localAddr))
                    val rawLen = packet.length
                    val data = String(packet.data, 0, rawLen)
                    android.util.Log.d("PointerService", "UDP:6533 recv from ${packet.address.hostAddress}:${packet.port} localAddr=${localAddr?.hostAddress} rawLen=$rawLen data=\"$data\"")
                    val values = data.trim().split(",").map { it.trim() }
                    if (values.size == 5) {
                        val abs_x = values[0].toInt()
                        val abs_y = values[1].toInt()
                        val show_int = values[2].toInt()
                        val downing_int = values[3].toInt()
                        android.util.Log.d("PointerService", "UDP:6533 parsed x=$abs_x y=$abs_y show=$show_int down=$downing_int")

                        Handler(Looper.getMainLooper()).post {
                            handlePointer(abs_x, abs_y, show_int, downing_int)
                        }
                        clients.add(ClientInfo(packet.address, packet.port, localAddr))
                    } else {
                        android.util.Log.w("PointerService", "UDP:6533 bad format: expected 5 fields, got ${values.size}")
                    }
                } catch (e: Exception) {
                    // socket 被 onDestroy 关闭后 receive 会立即抛异常，
                    // 若继续 while(true) 会空转占满 CPU，必须 break。
                    if (sock.isClosed) break
                    android.util.Log.e("PointerService", "UDP:6533 error", e)
                }
            }
        }
    }

    // 6534 端口：二进制协议，vmouse_t 结构体（小端序）
    // struct vmouse_t { int32_t x; int32_t y; uint8_t state; } // 9 bytes
    // state: bit0=show, bit1=down
    private fun startBinaryUdpReceiver() {
        val sock = socket6534 ?: return
        serviceScope.launch {
            // 使用大于协议长度的缓冲区，才能区分 9 字节合法包和超长数据报。
            val buffer = ByteArray(1024)
            while (true) {
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    sock.receive(packet)
                    val localAddr = findLocalAddressFor(packet.address)
                    val rawLen = packet.length
                    val hexDump = packet.data.take(rawLen).joinToString(" ") { "%02X".format(it) }
                    android.util.Log.d("PointerService", "UDP:6534 recv from ${packet.address.hostAddress}:${packet.port} localAddr=${localAddr?.hostAddress} len=$rawLen hex=[$hexDump]")
                    if (rawLen == 9) {
                        val bb = ByteBuffer.wrap(packet.data).order(ByteOrder.LITTLE_ENDIAN)
                        val x = bb.getInt()
                        val y = bb.getInt()
                        val state = bb.get().toInt() and 0xFF
                        val show = state and 0x01
                        val down = (state shr 1) and 0x01
                        android.util.Log.d("PointerService", "UDP:6534 parsed x=$x y=$y state=0x%02X show=$show down=$down".format(state))

                        Handler(Looper.getMainLooper()).post {
                            handlePointer(x, y, show, down)
                        }
                        clients.add(ClientInfo(packet.address, packet.port, localAddr))
                    } else {
                        android.util.Log.w("PointerService", "UDP:6534 bad length: expected 9, got $rawLen")
                    }
                } catch (e: Exception) {
                    if (sock.isClosed) break
                    android.util.Log.e("PointerService", "UDP:6534 error", e)
                }
            }
        }
    }

    // 6535 端口：TCP 二进制协议，支持多个客户端连接
    // 数据格式：2字节 header + 9字节 vmouse_t = 11字节
    // header 内容忽略，vmouse_t 与 6534 端口格式一致（小端序）
    // 连接建立后也会上报屏幕方向
    private fun startTcpServer() {
        val srv = serverSocket ?: return
        serviceScope.launch {
            android.util.Log.d("PointerService", "TCP:6535 server started, waiting for connections")
            while (true) {
                try {
                    val clientSocket = srv.accept()
                    val remoteAddr = clientSocket.remoteSocketAddress
                    tcpClients.add(clientSocket.getOutputStream())
                    android.util.Log.d("PointerService", "TCP:6535 client connected from $remoteAddr, total=${tcpClients.size}")
                    // 立即发送当前屏幕方向（外接屏接入期间恒为 0）
                    val rotation = effectiveRotation()
                    android.util.Log.d("PointerService", "TCP:6535 sending initial orientation=$rotation to $remoteAddr")
                    sendTcpOrientation(clientSocket.getOutputStream())
                    launch { handleTcpClient(clientSocket) }
                } catch (e: Exception) {
                    if (srv.isClosed) break
                    android.util.Log.e("PointerService", "TCP:6535 accept error", e)
                }
            }
        }
    }

    private suspend fun handleTcpClient(clientSocket: Socket) {
        val remote = clientSocket.remoteSocketAddress
        try {
            handleCursorStream(clientSocket, "TCP:6535")
        } finally {
            tcpClients.remove(clientSocket.getOutputStream())
            android.util.Log.d("PointerService", "TCP:6535 $remote cleaned up, remaining=${tcpClients.size}")
            try { clientSocket.close() } catch (_: Exception) {}
        }
    }

    /**
     * 11 字节光标包解析（6535 与 6536 共用）：
     *   55 AA | x int32 LE | y int32 LE | state u8
     *
     * 6536 上板子发的是同一套光标包，只是反方向（App → 板）换成完整状态帧。
     * 这样板子无论落在哪个端口，光标链路都不需要两套实现。
     */
    private suspend fun handleCursorStream(clientSocket: Socket, label: String) {
        val remote = clientSocket.remoteSocketAddress
        try {
            val input = clientSocket.getInputStream()
            val body = ByteArray(9)
            var packetCount = 0
            var syncMissCount = 0
            var state = TCP_STATE_SYNC
            var bodyOffset = 0

            while (true) {
                val b = input.read()
                if (b == -1) {
                    android.util.Log.d("PointerService", "$label $remote EOF")
                    break
                }

                when (state) {
                    TCP_STATE_SYNC -> {
                        if (b == 0x55) state = TCP_STATE_HEADER
                        // 不是 0x55 就继续等，不做任何操作
                    }
                    TCP_STATE_HEADER -> {
                        if (b == 0xAA) {
                            state = TCP_STATE_BODY
                            bodyOffset = 0
                        } else if (b == 0x55) {
                            // 0x55 可能是下一个包的开头，保持 HEADER 状态
                        } else {
                            syncMissCount++
                            android.util.Log.d("PointerService", "$label $remote sync miss #$syncMissCount, got 0x%02X after 0x55".format(b))
                            state = TCP_STATE_SYNC
                        }
                    }
                    TCP_STATE_BODY -> {
                        body[bodyOffset++] = b.toByte()
                        if (bodyOffset >= 9) {
                            // 完整包收到
                            state = TCP_STATE_SYNC
                            packetCount++

                            val bb = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
                            val x = bb.getInt()
                            val y = bb.getInt()
                            val st = bb.get().toInt() and 0xFF
                            val show = st and 0x01
                            val down = (st shr 1) and 0x01
                            val hexDump = body.joinToString(" ") { "%02X".format(it) }
                            android.util.Log.d("PointerService", "$label $remote #$packetCount hex=[$hexDump] x=$x y=$y state=0x%02X show=$show down=$down".format(st))

                            Handler(Looper.getMainLooper()).post {
                                handlePointer(x, y, show, down)
                            }
                        }
                    }
                }
            }
            android.util.Log.d("PointerService", "$label $remote stream ended, packets=$packetCount syncMisses=$syncMissCount")
        } catch (e: Exception) {
            android.util.Log.d("PointerService", "$label $remote disconnected: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun sendTcpOrientation(output: OutputStream) {
        try {
            // 外接屏接入期间初始方向同样恒为 0
            val rotation = effectiveRotation()
            val orientationByte: Byte = when (rotation) {
                Surface.ROTATION_0 -> 0x00
                Surface.ROTATION_90 -> 0x01
                Surface.ROTATION_180 -> 0x02
                Surface.ROTATION_270 -> 0x03
                else -> 0x00
            }
            output.write(byteArrayOf(orientationByte))
            output.flush()
            android.util.Log.d("PointerService", "TCP:6535 sent orientation=$rotation byte=0x%02X".format(orientationByte.toInt() and 0xFF))
        } catch (e: Exception) {
            android.util.Log.w("PointerService", "TCP:6535 send orientation failed: ${e.message}")
        }
    }

    // ---- 光标/状态链路（端口 6536，新协议；6535 为旧协议回退）----
    //
    // 板子优先连 6536（新）、失败才连 6535（旧）。6536 上双向：
    //   板子 → App：11 字节光标包（与 6535 相同）
    //   App → 板子：[55 AA][len][cmd][data] 完整状态帧（旋转 + 内/外屏信息）
    // 板端据此自动覆盖映射输出分辨率并更新旋转，用户无需手填「外接屏幕分辨率」。
    private fun startHostInfoServer() {
        if (hostInfoServerStarted) return
        hostInfoServerStarted = true

        // 2s 心跳：显示信息是幂等快照，丢帧由下一次补上；板端 10s 无新快照
        // 会自动回落槽位配置值（旧固件/App 被杀场景）。
        serviceScope.launch {
            while (true) {
                delay(HOST_INFO_HEARTBEAT_MS)
                sendHostInfoToAll()
            }
        }

        val srv = hostInfoServerSocket ?: return
        serviceScope.launch {
            while (true) {
                val client = try {
                    srv.accept()
                } catch (e: Exception) {
                    if (srv.isClosed) break
                    android.util.Log.e("PointerService", "Host info accept error", e)
                    continue
                }
                val remote = client.inetAddress?.hostAddress
                if (remote != HOST_INFO_BOARD_IP) {
                    android.util.Log.w("PointerService", "Host info reject remote=$remote")
                    try { client.close() } catch (_: Exception) {}
                    continue
                }
                client.tcpNoDelay = true
                val c = HostInfoClient(client, client.getOutputStream())
                hostInfoClients.add(c)
                android.util.Log.d("PointerService", "Host info client connected: $remote")
                sendHostInfo(c)

                // 6536 同时承载板子 → App 的 11 字节光标包；与 6535 共用解析器。
                serviceScope.launch {
                    try {
                        handleCursorStream(client, "TCP:6536")
                    } finally {
                        hostInfoClients.remove(c)
                        try { client.close() } catch (_: Exception) {}
                        android.util.Log.d("PointerService", "Host info client disconnected")
                    }
                }
            }
        }
    }

    /** 构造 HOST_INFO v1 帧；内置屏信息无效时返回 null（板端会忽略该帧）。 */
    private fun buildHostInfoFrame(): ByteArray? {
        val displays = displayManagerHelper.getAllDisplays()
        val internal = displays.firstOrNull { it.isInternal }
        val externals = displays.filter { !it.isInternal }
        // 光标目标屏是外接时优先报它；否则报第一个外接屏（HUD 展示用）
        val targetExternal = externals.firstOrNull { it.displayId == targetDisplayId }
        val external = targetExternal ?: externals.firstOrNull()

        // 内置屏按「当前生效方向」给出：与状态帧里的 rotation 同源（外接屏接入
        // 期间 effectiveRotation 恒为 0，不做交换）。6535 的 contain 在旋转之前
        // 执行，输出尺寸必须与截图内容处于同一坐标系，否则横屏时会按竖屏比例缩放。
        var iw = (internal?.width ?: 0).coerceIn(0, 65535)
        var ih = (internal?.height ?: 0).coerceIn(0, 65535)
        val rotation = effectiveRotation()
        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            val t = iw
            iw = ih
            ih = t
        }
        val rotByte = when (rotation) {
            Surface.ROTATION_90 -> 0x01
            Surface.ROTATION_180 -> 0x02
            Surface.ROTATION_270 -> 0x03
            else -> 0x00
        }
        val ew = (external?.width ?: 0).coerceIn(0, 65535)
        val eh = (external?.height ?: 0).coerceIn(0, 65535)
        if (iw == 0 || ih == 0) return null

        var flags = 0
        if (external != null && ew > 0 && eh > 0) flags = flags or 0x01
        if (targetExternal != null) flags = flags or 0x02

        // 完整状态：版本 + flags + 旋转 + 内置/外接分辨率。每次都是全量快照，
        // 板子按幂等覆盖，不依赖前后帧的增量。
        val dataLen = 11
        val frame = ByteArray(4 + dataLen)   // 55 AA len cmd + data
        frame[0] = 0x55.toByte()
        frame[1] = 0xAA.toByte()
        frame[2] = (1 + dataLen).toByte()    // len = cmd + data
        frame[3] = HOST_INFO_CMD.toByte()
        frame[4] = HOST_INFO_VER.toByte()
        frame[5] = flags.toByte()
        frame[6] = rotByte.toByte()
        putU16Le(frame, 7, iw)               // 内置宽高（当前生效方向）
        putU16Le(frame, 9, ih)
        putU16Le(frame, 11, ew)              // 外接宽高（模式分辨率；无外接为 0）
        putU16Le(frame, 13, eh)
        val displayList = displays.joinToString("; ") {
            "id=${it.displayId} name=${it.name} ${it.width}x${it.height} " +
                "internal=${it.isInternal}"
        }
        val desc = "int=${iw}x${ih} ext=${ew}x${eh} flags=$flags rot=$rotByte " +
                   "target=$targetDisplayId targetExt=$targetExternal displays=[$displayList]"
        if (desc != lastHostInfoLog) {
            lastHostInfoLog = desc
            android.util.Log.d("PointerService", "Host info frame: $desc")
        }
        return frame
    }

    private fun putU16Le(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v shr 8) and 0xFF).toByte()
    }

    private fun sendHostInfo(c: HostInfoClient) {
        val frame = buildHostInfoFrame() ?: return
        writeHostInfo(c, frame)
    }

    private fun sendHostInfoToAll() {
        if (hostInfoClients.isEmpty()) return
        // 显示回调在主线程；枚举显示器与 socket 写入都放到 IO，避免卡 UI。
        serviceScope.launch {
            if (hostInfoClients.isEmpty()) return@launch
            val frame = buildHostInfoFrame() ?: return@launch
            for (c in hostInfoClients) writeHostInfo(c, frame)
        }
    }

    private fun writeHostInfo(c: HostInfoClient, frame: ByteArray) {
        try {
            synchronized(c.out) {
                c.out.write(frame)
                c.out.flush()
            }
        } catch (e: Exception) {
            hostInfoClients.remove(c)
            try { c.socket.close() } catch (_: Exception) {}
        }
    }

    private fun handlePointer(abs_x: Int, abs_y: Int, show_int: Int, downing_int: Int) {
        android.util.Log.d("PointerService", "handlePointer x=$abs_x y=$abs_y show=$show_int down=$downing_int renderer=${renderer?.javaClass?.simpleName}")
        if (show_int == 1) {
            if (!isShow) {
                showPointer()
            }
            // 去重：坐标/按下状态未变化时跳过窗口更新。setPosition 每次都是
            // updateViewLayout / window.attributes 的 binder IPC，控制端重复发包
            // （可达 250Hz）时能显著降低系统调用与主线程负载。
            if (abs_x != lastX || abs_y != lastY) {
                lastX = abs_x
                lastY = abs_y
                renderer?.setPosition(abs_x, abs_y)
            }
            if (downing_int != lastDown) {
                lastDown = downing_int
                renderer?.setScale(if (downing_int == 1) 0.95f else 1.0f)
            }
            if (downing_int == 1) {
                // 按下时持续上报屏幕方向，但节流到 1Hz：指针事件最高 250Hz，
                // 否则每秒会新建数百个协程向 Pico 回发冗余字节。
                // 方向真正变化时还有 DisplayListener 兜底，不会漏发。
                val now = SystemClock.elapsedRealtime()
                if (now - lastDownOrientationSendMs >= 1000) {
                    lastDownOrientationSendMs = now
                    sendDeviceOrientation(getDeviceRotation())
                }
            }
        } else {
            if (isShow) {
                removePointer()
            }
        }
    }

    private fun showPointer() {
        renderer?.show()
        sendDeviceOrientation(getDeviceRotation())
        isShow = true
    }

    private fun removePointer() {
        renderer?.hide()
        isShow = false
    }

    private fun getDeviceRotation(): Int {
        val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            displayManager.getDisplay(Display.DEFAULT_DISPLAY)
        } else {
            @Suppress("DEPRECATION")
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay
        }
        return display?.rotation ?: Surface.ROTATION_0
    }

    /**
     * 是否接入了真实外接显示器（HDMI/DP/无线投屏）。与 MainActivity 的显示器选择
     * 列表同源：DisplayManagerHelper 枚举时只保留内置屏和带 FLAG_PRESENTATION
     * 的屏（虚拟显示器被排除；且系统录屏的私有虚拟屏枚举不到但仍会触发
     * DisplayListener 回调，故接入/断开判定必须走本枚举，不能只看回调的 displayId）。
     */
    private fun hasExternalDisplay(): Boolean {
        return displayManagerHelper.getAllDisplays().any { !it.isInternal }
    }

    /**
     * 当前应上报的方向：外接屏接入期间恒为 ROTATION_0，否则为手机真实旋转。
     */
    private fun effectiveRotation(): Int {
        return if (externalDisplayConnected) Surface.ROTATION_0 else getDeviceRotation()
    }

    private fun sendDeviceOrientation(rotation: Int) {
        // 兜底：外接屏接入期间无论调用方传入什么都发送 0
        val effective = if (externalDisplayConnected) Surface.ROTATION_0 else rotation
        val orientationByte: Byte = when (effective) {
            Surface.ROTATION_0 -> 0x00
            Surface.ROTATION_90 -> 0x01
            Surface.ROTATION_180 -> 0x02
            Surface.ROTATION_270 -> 0x03
            else -> 0x00
        }
        android.util.Log.d("PointerService", "sendDeviceOrientation rotation=$effective byte=0x%02X udpClients=${clients.size} tcpClients=${tcpClients.size}".format(orientationByte.toInt() and 0xFF))
        serviceScope.launch {
            val data = byteArrayOf(orientationByte)
            val deadClients = mutableListOf<ClientInfo>()
            clients.forEach { client ->
                try {
                    val packet = DatagramPacket(data, data.size, client.remoteAddr, client.remotePort)
                    // 绑定到接收该客户端数据的本地网卡发包，解决多网卡路由问题
                    val sendSocket = client.localAddr?.let { localAddr ->
                        // computeIfAbsent 原子地创建并缓存，避免并发重复建 socket
                        sendSockets.computeIfAbsent(localAddr) {
                            android.util.Log.d("PointerService", "UDP sendSocket created for localAddr=${localAddr.hostAddress}")
                            DatagramSocket(0, localAddr)
                        }
                    } ?: socket ?: return@forEach  // 找不到本地地址时 fallback 到默认 socket
                    sendSocket.send(packet)
                    android.util.Log.d("PointerService", "UDP sent orientation=0x%02X to ${client.remoteAddr.hostAddress}:${client.remotePort} via ${client.localAddr?.hostAddress ?: "default"}".format(orientationByte.toInt() and 0xFF))
                } catch (e: Exception) {
                    android.util.Log.w("PointerService", "UDP send failed to ${client.remoteAddr.hostAddress}:${client.remotePort}: ${e.message}, removing client")
                    deadClients.add(client)
                }
            }
            clients.removeAll(deadClients.toSet())
            val tcpData = byteArrayOf(orientationByte)
            val dead = mutableListOf<OutputStream>()
            tcpClients.forEach { output ->
                try {
                    output.write(tcpData)
                    output.flush()
                } catch (e: Exception) {
                    dead.add(output)
                }
            }
            if (dead.isNotEmpty()) {
                android.util.Log.d("PointerService", "TCP orientation send failed to ${dead.size} client(s), removing")
            }
            tcpClients.removeAll(dead.toSet())
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopForeground(STOP_FOREGROUND_REMOVE)
        removeExistingPointer()
        socket?.close(); socket = null
        socket6534?.close(); socket6534 = null
        sendSockets.values.forEach { try { it.close() } catch (_: Exception) {} }
        sendSockets.clear()
        serverSocket?.close(); serverSocket = null
        tcpClients.forEach { try { it.close() } catch (_: Exception) {} }
        tcpClients.clear()
        hostInfoServerSocket?.close(); hostInfoServerSocket = null
        hostInfoClients.forEach { try { it.socket.close() } catch (_: Exception) {} }
        hostInfoClients.clear()
        displayListener?.let {
            val displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            displayManager.unregisterDisplayListener(it)
        }
        displayListener = null
        serviceScope.cancel()
        // 端口绑定失败时已在 onCreate 广播 ERROR，不应再覆盖为 STOPPED
        if (portsBound) {
            sendStatusBroadcast(STATUS_STOPPED, "服务已停止")
        }
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }

    // ---- 渲染器抽象 ----

    private interface PointerRenderer {
        fun show()
        fun hide()
        fun setPosition(x: Int, y: Int)
        fun setScale(scale: Float)
        fun refreshIcon()
        /** 切换实验性实心光标模式：是否可穿透触摸 + 透明度（4px 偏移不变） */
        fun setSolidCursor(enabled: Boolean)
        fun destroy()
    }

    /**
     * 光标透明度：默认半透明（穿透模式下系统对遮挡触摸的窗口透明度有要求）；
     * 实心模式完全不透明。
     */
    private fun cursorAlpha(solid: Boolean): Float = if (solid) 1f else 0.75f

    private fun loadCursorDrawable(): android.graphics.drawable.Drawable =
        CursorImages.loadDrawable(this)

    /** 创建光标 ImageView，左上角为锚点 */
    private fun createPointerImageView(): ImageView {
        return ImageView(this).apply {
            setImageDrawable(loadCursorDrawable())
            alpha = 0f
            pivotX = 0f
            pivotY = 0f
        }
    }

    private fun fade(view: View, to: Float) {
        val animator = ObjectAnimator.ofFloat(view, "alpha", view.alpha, to)
        animator.duration = 200
        animator.start()
    }

    /**
     * 计算目标显示器相对内置屏的密度缩放比例。
     * 光标位图是固定像素尺寸，在低 DPI 大屏上会显得过大；按密度比例缩放后，
     * 光标在外接屏上的物理大小与内置屏（手机）保持一致，无需用户手动调整。
     */
    private fun densityScaleFor(display: Display): Float {
        val internalDpi = resources.displayMetrics.densityDpi
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)
        val targetDpi = metrics.densityDpi
        if (internalDpi <= 0 || targetDpi <= 0) return 1f
        return targetDpi.toFloat() / internalDpi.toFloat()
    }

    /** 内置屏：WindowManager 覆盖层 */
    private inner class OverlayRenderer(context: Context) : PointerRenderer {
        private val windowManager =
            context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        private val imageView = createPointerImageView()
        private var solid = this@PointerService.solidCursor
        private var attached = false
        private var visible = false

        /** 实心模式移除 FLAG_NOT_TOUCHABLE，让窗口拦截光标区域的触摸 */
        private fun buildFlags(): Int {
            var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            if (!solid) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            return flags
        }

        private val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                WindowManager.LayoutParams.TYPE_PHONE,
            buildFlags(),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }

        override fun show() {
            if (!attached) {
                try {
                    windowManager.addView(imageView, params)
                    attached = true
                } catch (e: Exception) {
                    android.util.Log.e("PointerService", "Overlay addView failed", e)
                }
            }
            visible = true
            fade(imageView, cursorAlpha(solid))
        }

        override fun hide() {
            visible = false
            fade(imageView, 0f)
        }

        override fun setPosition(x: Int, y: Int) {
            if (!attached) return
            // 与外接屏一致：固定偏移 4px，触摸点落在窗口之外
            params.x = x + CURSOR_OFFSET_PX
            params.y = y + CURSOR_OFFSET_PX
            try {
                windowManager.updateViewLayout(imageView, params)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        override fun setScale(scale: Float) {
            imageView.scaleX = scale
            imageView.scaleY = scale
        }

        override fun refreshIcon() {
            imageView.setImageDrawable(loadCursorDrawable())
        }

        override fun setSolidCursor(enabled: Boolean) {
            if (solid == enabled) return
            solid = enabled
            if (attached) {
                params.flags = buildFlags()
                try {
                    windowManager.updateViewLayout(imageView, params)
                } catch (e: Exception) {
                    android.util.Log.e("PointerService", "Overlay update flags failed", e)
                }
            }
            if (visible) fade(imageView, cursorAlpha(solid))
        }

        override fun destroy() {
            if (attached) {
                try {
                    windowManager.removeView(imageView)
                } catch (e: Exception) {
                    // ignore
                }
                attached = false
            }
        }
    }

    /** 外接屏：Presentation（绑定到指定 Display） */
    private inner class PresentationRenderer(
        context: Context,
        display: Display
    ) : PointerRenderer {
        // 按目标显示器密度缩放，使光标物理大小与内置屏一致
        private val baseScale = densityScaleFor(display)
        private var solid = this@PointerService.solidCursor
        private val imageView = createPointerImageView()
        private var visible = false

        /** 实心模式移除 FLAG_NOT_TOUCHABLE，让窗口拦截光标区域的触摸 */
        private fun buildFlags(): Int {
            var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            if (!solid) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            return flags
        }
        private val container = FrameLayout(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            addView(
                imageView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.START
                )
            )
        }
        private val presentation = Presentation(context, display).apply {
            setCancelable(false)
            setContentView(container)
            window?.apply {
                // 不要调用 setType 覆盖窗口类型：Presentation 内部已用
                // TYPE_PRESENTATION(2037) 创建了绑定到目标 Display 的 window context，
                // 强行改成 TYPE_APPLICATION_OVERLAY(2038) 会导致 window type mismatch 异常。
                addFlags(buildFlags())
                clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                // 关键：窗口设为光标大小(WRAP_CONTENT)并按坐标移动，而非全屏容器。
                // 全屏 Presentation 窗口即使带 FLAG_NOT_TOUCHABLE 也会拦截外接屏触摸，
                // 改成跟随坐标的小窗口后，行为与内置屏 OverlayRenderer 一致，触摸正常穿透。
                setLayout(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT
                )
                val lp = attributes
                lp.gravity = Gravity.TOP or Gravity.START
                lp.x = 0
                lp.y = 0
                attributes = lp
            }
        }
        private var shown = false

        override fun show() {
            if (!shown) {
                try {
                    presentation.show()
                    shown = true
                    android.util.Log.d(
                        "PointerService",
                        "Presentation shown on display ${presentation.display?.displayId}, baseScale=$baseScale"
                    )
                    // 双重防护：FLAG_NOT_TOUCHABLE 在 Window 级别，但 Dialog 的 DecorView
                    // 默认实现仍可能消费触摸事件。在 View 层面也显式禁用，确保触摸穿透。
                    presentation.window?.decorView?.apply {
                        isClickable = false
                        isFocusable = false
                        setOnTouchListener { _, _ -> false }
                    }
                    container.isClickable = false
                    container.isFocusable = false
                    container.setOnTouchListener { _, _ -> false }
                } catch (e: Exception) {
                    android.util.Log.e("PointerService", "Presentation show failed", e)
                }
            }
            imageView.scaleX = baseScale
            imageView.scaleY = baseScale
            visible = true
            fade(imageView, cursorAlpha(solid))
        }

        override fun hide() {
            visible = false
            fade(imageView, 0f)
        }

        override fun setPosition(x: Int, y: Int) {
            // 移动整个光标小窗口，而非在全屏窗口内 translation，
            // 这样窗口仅覆盖光标自身像素，外接屏其余区域触摸正常穿透。
            val window = presentation.window ?: return
            val lp = window.attributes
            // 固定偏移 4px：触摸点落在光标窗口之外，避免被 DecorView 拦截，
            // 直接穿透到下方应用。内外屏一致，与实心光标开关无关。
            lp.x = x + CURSOR_OFFSET_PX
            lp.y = y + CURSOR_OFFSET_PX
            // 显式重置 flags，确保某些 ROM 在 attributes 赋回时不会丢失标志
            lp.flags = buildFlags()
            try {
                window.attributes = lp
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        override fun setScale(scale: Float) {
            // 按压系数叠加到密度基准缩放上
            imageView.scaleX = baseScale * scale
            imageView.scaleY = baseScale * scale
        }

        override fun refreshIcon() {
            // 窗口是 WRAP_CONTENT，换图后 ImageView requestLayout 会带着窗口一起重排
            imageView.setImageDrawable(loadCursorDrawable())
        }

        override fun setSolidCursor(enabled: Boolean) {
            if (solid == enabled) return
            solid = enabled
            val window = presentation.window
            if (window != null) {
                val lp = window.attributes
                lp.flags = buildFlags()
                try {
                    window.attributes = lp
                } catch (e: Exception) {
                    android.util.Log.e("PointerService", "Presentation update flags failed", e)
                }
            }
            if (visible) fade(imageView, cursorAlpha(solid))
        }

        override fun destroy() {
            try {
                presentation.dismiss()
            } catch (e: Exception) {
                // ignore
            }
            shown = false
        }
    }
}
