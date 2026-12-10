package com.gtm.vpointer

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * 开发板原生口 USB 直连通道（与 TCP 6536 同协议，不依赖网卡）。
 *
 * 开发板在参数配置里打开「USB 直连（vPointer）」后，配置描述符末尾多一个 vendor 接口：
 *   class 0xFF / subclass 0x56 / protocol 0x50，bulk OUT + bulk IN（64B）。
 * **按接口类识别，不看 VID/PID**——设备身份用户可改。
 *
 *   设备 → App（IN）：11B 光标包，交给 [CursorPacketParser]；
 *   App → 设备（OUT）：HOST_INFO 状态帧（与 6536 相同字节）。
 *
 * 板端只在「收到过 App 的 OUT 字节、且 10s 内持续有」时才写 IN，所以**打开后必须立即发一帧
 * 状态，之后至少每 2s 一帧**（PointerService 的心跳已经满足）。
 *
 * 读线程用阻塞 bulkTransfer（带超时）；断开靠 USB_DEVICE_DETACHED 广播或读写报错。
 */
class UsbLinkTransport(
    private val context: Context,
    private val onPointer: (x: Int, y: Int, show: Int, down: Int) -> Unit,
    /** 连接建立时立即发送的状态帧（null = 暂无，可等下一次心跳） */
    private val initialFrame: () -> ByteArray?,
) {
    companion object {
        private const val TAG = "UsbLink"
        const val ITF_CLASS = 0xFF
        const val ITF_SUBCLASS = 0x56
        const val ITF_PROTOCOL = 0x50
        private const val ACTION_PERMISSION = "com.gtm.vpointer.USB_LINK_PERMISSION"
        private const val IO_TIMEOUT_MS = 200

        /** 找到带 vPointer 直连接口的设备（只看接口类） */
        fun findLinkInterface(device: UsbDevice): UsbInterface? {
            for (i in 0 until device.interfaceCount) {
                val itf = device.getInterface(i)
                if (itf.interfaceClass == ITF_CLASS &&
                    itf.interfaceSubclass == ITF_SUBCLASS &&
                    itf.interfaceProtocol == ITF_PROTOCOL) return itf
            }
            return null
        }
    }

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val lock = Any()

    // 以下由 lock 保护
    private var device: UsbDevice? = null
    private var connection: UsbDeviceConnection? = null
    private var itf: UsbInterface? = null
    private var epIn: UsbEndpoint? = null
    private var epOut: UsbEndpoint? = null
    private var reader: Thread? = null
    @Volatile private var running = false
    private var permissionPending = false
    private var started = false

    val isConnected: Boolean get() = synchronized(lock) { connection != null }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val dev: UsbDevice? = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION") intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            }
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    Log.d(TAG, "attached ${dev?.deviceName}")
                    tryConnect()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val cur = synchronized(lock) { device }
                    if (dev != null && cur != null && dev.deviceName == cur.deviceName) {
                        Log.d(TAG, "detached ${dev.deviceName}")
                        close("detached")
                    }
                }
                ACTION_PERMISSION -> {
                    synchronized(lock) { permissionPending = false }
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    Log.d(TAG, "permission result granted=$granted")
                    if (granted) tryConnect()
                }
            }
        }
    }

    fun start() {
        synchronized(lock) {
            if (started) return
            started = true
        }
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_PERMISSION)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        tryConnect()
    }

    fun stop() {
        synchronized(lock) {
            if (!started) return
            started = false
        }
        try { context.unregisterReceiver(receiver) } catch (_: Exception) {}
        close("stop")
    }

    /** 已连接就什么都不做；否则找设备 → 需要时申请权限 → 打开。可重复调用。 */
    fun tryConnect() {
        synchronized(lock) {
            if (!started || connection != null) return
        }
        val found = usbManager.deviceList.values.firstNotNullOfOrNull { d ->
            findLinkInterface(d)?.let { d to it }
        }
        if (found == null) {
            Log.d(TAG, "no device with vPointer link interface")
            return
        }
        val (dev, linkItf) = found
        if (!usbManager.hasPermission(dev)) {
            requestPermission(dev)
            return
        }
        open(dev, linkItf)
    }

    private fun requestPermission(dev: UsbDevice) {
        synchronized(lock) {
            if (permissionPending) return
            permissionPending = true
        }
        // 系统会往这个 Intent 里填 EXTRA_DEVICE / EXTRA_PERMISSION_GRANTED，所以必须 MUTABLE；
        // Android 14 起 MUTABLE 只允许显式 Intent → setPackage。
        val intent = Intent(ACTION_PERMISSION).setPackage(context.packageName)
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(context, 0, intent, flags)
        Log.d(TAG, "request permission for ${dev.deviceName}")
        usbManager.requestPermission(dev, pi)
    }

    private fun open(dev: UsbDevice, linkItf: UsbInterface) {
        var inEp: UsbEndpoint? = null
        var outEp: UsbEndpoint? = null
        for (i in 0 until linkItf.endpointCount) {
            val ep = linkItf.getEndpoint(i)
            if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
            if (ep.direction == UsbConstants.USB_DIR_IN) inEp = ep else outEp = ep
        }
        if (inEp == null || outEp == null) {
            Log.w(TAG, "link interface has no bulk IN/OUT")
            return
        }
        val conn = usbManager.openDevice(dev) ?: run {
            Log.w(TAG, "openDevice failed")
            return
        }
        if (!conn.claimInterface(linkItf, true)) {
            Log.w(TAG, "claimInterface failed")
            conn.close()
            return
        }
        synchronized(lock) {
            if (!started || connection != null) {  // 与 stop()/并发连接竞争
                conn.releaseInterface(linkItf); conn.close(); return
            }
            device = dev; connection = conn; itf = linkItf; epIn = inEp; epOut = outEp
            running = true
        }
        Log.d(TAG, "connected ${dev.deviceName} itf=${linkItf.id} in=0x%02X out=0x%02X"
            .format(inEp.address, outEp.address))

        // 先发一帧状态：板端收到 OUT 字节才开始写 IN
        initialFrame()?.let { send(it) }

        val parser = CursorPacketParser(onPointer)   // 每次打开一个新解析器，不继承半包
        reader = Thread({
            val buf = ByteArray(inEp.maxPacketSize.coerceAtLeast(64))
            while (running) {
                val n = conn.bulkTransfer(inEp, buf, buf.size, IO_TIMEOUT_MS)
                if (n > 0) parser.feed(buf, n)
                // n < 0：超时或错误（API 不区分）；真正断开由 DETACHED 广播收尾
            }
            Log.d(TAG, "reader exit, packets=${parser.packets} syncMisses=${parser.syncMisses}")
        }, "vpointer-usb-link").apply { isDaemon = true; start() }
    }

    /** 发一帧（状态帧/心跳）。未连接时直接返回 false。 */
    fun send(frame: ByteArray): Boolean {
        val (conn, out) = synchronized(lock) { connection to epOut }
        if (conn == null || out == null) return false
        val n = synchronized(out) { conn.bulkTransfer(out, frame, frame.size, IO_TIMEOUT_MS) }
        if (n != frame.size) Log.w(TAG, "send ${frame.size}B failed (ret=$n)")
        return n == frame.size
    }

    private fun close(reason: String) {
        val conn: UsbDeviceConnection?
        val linkItf: UsbInterface?
        val r: Thread?
        synchronized(lock) {
            running = false
            conn = connection; linkItf = itf; r = reader
            connection = null; device = null; itf = null; epIn = null; epOut = null; reader = null
        }
        if (conn == null) return
        try { r?.join(IO_TIMEOUT_MS * 2L) } catch (_: InterruptedException) {}
        try { linkItf?.let { conn.releaseInterface(it) } } catch (_: Exception) {}
        try { conn.close() } catch (_: Exception) {}
        Log.d(TAG, "closed ($reason)")
    }
}
