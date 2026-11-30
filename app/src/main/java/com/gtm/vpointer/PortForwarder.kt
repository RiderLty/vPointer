package com.gtm.vpointer

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections

/**
 * 纯应用层 TCP 端口转发，用于替代：
 *   socat TCP4-LISTEN:8000,bind=0.0.0.0,reuseaddr,fork \
 *         TCP4:192.168.73.1:80,so-bindtodevice=eth0
 *
 * SO_BINDTODEVICE 本身需要 root，非系统 App 不可用，因此改用等价的 Android 方式：
 *  - 目标网卡按「子网包含 [TARGET_HOST]」识别（本机 IP 与目标同网段，如本机 192.168.73.2 与
 *    目标 192.168.73.1）。Android 6+ 无法可靠读取网卡 MAC，故改用 IP 子网匹配。
 *    再通过 [ConnectivityManager] 找到同名 [Network]，对上游 Socket 调用 [Network.bindSocket]，
 *    强制其流量走该网络（等价于 so-bindtodevice）。
 *  - 若该网卡仅作为裸网卡存在、未被系统登记为 Network，则回退到把 Socket 的源地址
 *    绑定到该网卡的 IPv4 地址，Linux 依据源地址选择出口网卡。
 *
 * 目标网卡热插拔由 NetworkCallback + 2 秒轮询兜底感知：网卡在则转发，拔出则暂停上游
 * 连接（监听 socket 一直保留），重新插入自动恢复。
 */
class PortForwarder(
    private val context: Context,
    private val onStatus: (Status, String) -> Unit,
    private val onNics: (List<NicInfo>) -> Unit
) {
    enum class Status { STARTED, IFACE_UP, IFACE_DOWN, ERROR }

    companion object {
        const val TARGET_HOST = "192.168.73.1"
        const val TARGET_PORT = 80
        private const val TAG = "PortForwarder"
        private const val BUFFER = 8192
        private const val CONNECT_TIMEOUT_MS = 5000
        private const val RESCAN_INTERVAL_MS = 2000L
        /** vPointer 自身占用的端口，转发监听不得使用（6536 = 宿主显示信息）。 */
        val RESERVED_PORTS = setOf(6533, 6534, 6535, 6536)
    }

    @Volatile private var server: ServerSocket? = null
    @Volatile private var running = false
    @Volatile private var listenPort = 0

    // 目标网卡检测结果（按 IP 子网识别）
    @Volatile private var targetNetwork: Network? = null
    @Volatile private var targetInterfaceName: String? = null
    @Volatile private var targetLocalIp: InetAddress? = null

    private val connections = Collections.synchronizedSet(HashSet<Socket>())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var connMgr: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    val isRunning: Boolean get() = running

    /** 启动监听。端口绑定失败会回调 ERROR 并保持未运行状态。 */
    @Synchronized
    fun start(port: Int) {
        if (running) {
            Log.w(TAG, "start() ignored: already running on :$listenPort")
            return
        }
        if (port in RESERVED_PORTS) {
            Log.e(TAG, "refuse reserved port :$port")
            onStatus(Status.ERROR, "端口 $port 被 vPointer 自身占用，请换一个")
            return
        }
        val s = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port)) // 0.0.0.0:port
            }
        } catch (e: Exception) {
            Log.e(TAG, "bind :$port failed", e)
            onStatus(Status.ERROR, "端口 $port 绑定失败: ${e.message}")
            return
        }
        server = s
        listenPort = port
        running = true

        connMgr = context.getSystemService(ConnectivityManager::class.java)
        registerInterfaceMonitor()

        onStatus(Status.STARTED, "转发已启动，监听 0.0.0.0:$port → $TARGET_HOST:$TARGET_PORT")
        rescanTarget(forceNotify = true) // 立即上报一次当前网卡状态
        acceptLoop()
    }

    /** 停止监听并关闭所有连接。静默（不回调），由调用方负责上报 STOPPED。 */
    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        unregisterInterfaceMonitor()
        server?.let { runCatching { it.close() } }
        server = null
        synchronized(connections) {
            connections.forEach { runCatching { it.close() } }
            connections.clear()
        }
        // 只取消当前任务，保留 Scope 供同一实例后续重新 start() 使用。
        scope.coroutineContext.cancelChildren()
        listenPort = 0
        targetNetwork = null
        targetInterfaceName = null
        targetLocalIp = null
    }

    private fun acceptLoop() {
        val srv = server ?: return
        scope.launch {
            while (running) {
                val client = try {
                    srv.accept()
                } catch (e: Exception) {
                    if (running) Log.w(TAG, "accept failed: ${e.message}")
                    break
                }
                launch { handle(client) }
            }
        }
    }

    private suspend fun handle(client: Socket) {
        connections += client
        try {
            val upstream = connectUpstream() ?: return // 目标网卡缺失或上游不可达：直接关闭本连接
            try {
                val cIn = client.getInputStream()
                val cOut = client.getOutputStream()
                val uIn = upstream.getInputStream()
                val uOut = upstream.getOutputStream()
                // 任一方向结束即收尾，关闭两端以解除对侧阻塞读
                val done = CompletableDeferred<Unit>()
                val a = scope.launch { runCatching { pump(cIn, uOut) }; done.complete(Unit) }
                val b = scope.launch { runCatching { pump(uIn, cOut) }; done.complete(Unit) }
                done.await()
                runCatching { client.close() }
                runCatching { upstream.close() }
                a.join(); b.join()
            } finally {
                runCatching { upstream.close() }
            }
        } finally {
            connections -= client
            runCatching { client.close() }
        }
    }

    private fun connectUpstream(): Socket? {
        val net = targetNetwork
        val localIp = targetLocalIp
        if (net == null && localIp == null) {
            Log.w(TAG, "upstream rejected: target network not present")
            return null
        }
        var s = Socket()
        try {
            var boundToNetwork = false
            if (net != null) {
                boundToNetwork = runCatching {
                    net.bindSocket(s)
                    true
                }.getOrElse {
                    Log.w(TAG, "network.bindSocket failed: ${it.message}")
                    runCatching { s.close() }
                    // 某些实现可能在抛异常前已经修改了 Socket 状态，使用新 Socket 做源地址回退。
                    s = Socket()
                    false
                }
            }
            if (net != null && !boundToNetwork && localIp == null) {
                s.close()
                return null
            }
            // bindSocket 失败时必须继续尝试源地址绑定，否则连接可能走默认网卡。
            if (!boundToNetwork && localIp != null) {
                try {
                    s.bind(InetSocketAddress(localIp, 0))
                } catch (e: Exception) {
                    Log.w(TAG, "bind localIp failed: ${e.message}")
                    s.close()
                    return null
                }
            }
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(TARGET_HOST, TARGET_PORT), CONNECT_TIMEOUT_MS)
            return s
        } catch (e: Exception) {
            Log.w(TAG, "upstream connect to $TARGET_HOST:$TARGET_PORT failed: ${e.message}")
            runCatching { s.close() }
            return null
        }
    }

    private suspend fun pump(input: InputStream, output: OutputStream) {
        val buf = ByteArray(BUFFER)
        while (true) {
            val n = try {
                input.read(buf)
            } catch (e: Exception) {
                break
            }
            if (n <= 0) break
            try {
                output.write(buf, 0, n)
                output.flush()
            } catch (e: Exception) {
                break
            }
        }
    }

    // ---------------- 目标网卡检测 / 热插拔 ----------------

    private fun registerInterfaceMonitor() {
        val cm = connMgr ?: return
        val request = try {
            NetworkRequest.Builder().clearCapabilities().build() // 匹配所有网络
        } catch (e: Exception) {
            Log.w(TAG, "build NetworkRequest failed: ${e.message}")
            return
        }
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { rescanTarget() }
            override fun onLost(network: Network) { rescanTarget() }
        }
        networkCallback = cb
        try {
            cm.registerNetworkCallback(request, cb)
        } catch (e: Exception) {
            Log.w(TAG, "registerNetworkCallback failed: ${e.message}")
        }
        // 轮询兜底：即使回调未覆盖，也能在 2s 内感知热插拔
        scope.launch {
            while (running) {
                delay(RESCAN_INTERVAL_MS)
                rescanTarget()
            }
        }
    }

    private fun unregisterInterfaceMonitor() {
        val cm = connMgr
        val cb = networkCallback
        if (cm != null && cb != null) {
            runCatching { cm.unregisterNetworkCallback(cb) }
        }
        networkCallback = null
    }

    /**
     * 重新探测目标网卡：按「子网包含 [TARGET_HOST]」识别（本机 IP 与目标同网段，如本机 192.168.73.2
     * 与目标 192.168.73.1）。Android 6+ 无法可靠读取网卡 MAC，故改用 IP 子网匹配。
     * 单次枚举所有网卡，同时产出：
     *  - 命中的 name / localIp（用于 ConnectivityManager 找 Network 与状态上报）
     *  - 完整网卡列表（经 onNics 回传 UI 展示诊断）
     * onStatus 仅在状态变化（或 forceNotify）时回调，避免通知/日志刷屏；onNics 每次都回调以保持列表新鲜。
     */
    @Synchronized
    fun rescanTarget(forceNotify: Boolean = false) {
        val cm = connMgr

        // 1) 单次枚举：收集所有网卡的 IPv4 列表，并按子网找出目标网卡
        var name: String? = null
        var localIp: InetAddress? = null
        val nics = mutableListOf<NicInfo>()
        try {
            val remote = InetAddress.getByName(TARGET_HOST)
            val ifaces = NetworkInterface.getNetworkInterfaces()
            if (ifaces != null) {
                for (ni in ifaces) {
                    if (ni.isLoopback) continue
                    val ipv4s = mutableListOf<String>()
                    var isTarget = false
                    if (ni.isUp) {
                        for (ia in ni.interfaceAddresses) {
                            val addr = ia.address ?: continue
                            if (addr is Inet4Address && !addr.isLoopbackAddress) {
                                ipv4s += addr.hostAddress
                                if (sameSubnet(addr, ia.networkPrefixLength, remote)) {
                                    isTarget = true
                                    if (name == null) { name = ni.name; localIp = addr }
                                }
                            }
                        }
                    }
                    nics += NicInfo(ni.name, ipv4s, ni.isUp, isTarget)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "NetworkInterface 枚举失败: ${e.message}")
        }
        onNics(nics)

        // 2) 用名称在 ConnectivityManager 里找对应的 Network（用于 bindSocket）
        var foundNet: Network? = null
        if (name != null && cm != null) {
            try {
                for (n in cm.allNetworks) {
                    val iface = runCatching { cm.getLinkProperties(n)?.interfaceName }.getOrNull()
                    if (iface != null && iface == name) {
                        foundNet = n; break
                    }
                }
            } catch (e: SecurityException) {
                // 缺 ACCESS_NETWORK_STATE 时跳过 ConnectivityManager，回退到源地址绑定
                Log.w(TAG, "ConnectivityManager access denied (ACCESS_NETWORK_STATE?): ${e.message}")
            }
        }

        val wasUp = targetNetwork != null || targetLocalIp != null
        targetNetwork = foundNet
        targetInterfaceName = name
        targetLocalIp = localIp
        val nowUp = foundNet != null || localIp != null

        if (forceNotify || nowUp != wasUp) {
            val (status, msg) = if (nowUp) {
                Status.IFACE_UP to "网卡已连接 ($name / ${localIp?.hostAddress})，正在转发 0.0.0.0:$listenPort → $TARGET_HOST:$TARGET_PORT"
            } else {
                Status.IFACE_DOWN to "未找到子网含 $TARGET_HOST 的网卡，转发暂停（保持监听 0.0.0.0:$listenPort）"
            }
            onStatus(status, msg)
        }
    }

    /**
     * 判断 local 与 remote 是否同子网（按 prefix length 计算掩码），与
     * PointerService.findLocalAddressFor 使用同一套算法。
     */
    private fun sameSubnet(local: InetAddress, prefix: Short, remote: InetAddress): Boolean {
        val lb = local.address
        val rb = remote.address
        if (lb.size != rb.size) return false
        val prefixLength = prefix.toInt()
        if (prefixLength !in 0..(lb.size * 8)) return false
        val fullBytes = prefixLength / 8
        val remainBits = prefixLength % 8
        for (i in 0 until fullBytes) {
            if (lb[i] != rb[i]) return false
        }
        if (remainBits > 0 && fullBytes < lb.size) {
            val mask = (0xFF shl (8 - remainBits)) and 0xFF
            if ((lb[fullBytes].toInt() and mask) != (rb[fullBytes].toInt() and mask)) return false
        }
        return true
    }
}
