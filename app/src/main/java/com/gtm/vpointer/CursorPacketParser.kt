package com.gtm.vpointer

/**
 * 11 字节光标包的流式解析器（TCP 6535/6536 与 USB 直连共用）：
 *   55 AA | x int32 LE | y int32 LE | state u8（bit0=show，bit1=down）
 *
 * 字节流可以任意切分（TCP 分段、USB 一次 bulk 读到多包或半包都行）。
 * 每条连接/每次打开 USB 接口用**一个新实例或 reset()**，避免上一次的半包被当成续传。
 */
class CursorPacketParser(
    private val onPacket: (x: Int, y: Int, show: Int, down: Int) -> Unit,
) {
    private companion object {
        const val SYNC = 0      // 等待 0x55
        const val HEADER = 1    // 已收到 0x55，等待 0xAA
        const val BODY = 2      // 读取 9 字节 body
    }

    private var state = SYNC
    private val body = ByteArray(9)
    private var off = 0

    var packets = 0L
        private set
    var syncMisses = 0L
        private set

    fun reset() {
        state = SYNC
        off = 0
    }

    fun feed(buf: ByteArray, len: Int) {
        for (i in 0 until len) feed(buf[i].toInt() and 0xFF)
    }

    fun feed(b: Int) {
        when (state) {
            SYNC -> if (b == 0x55) state = HEADER
            HEADER -> when (b) {
                0xAA -> { state = BODY; off = 0 }
                0x55 -> { /* 0x55 可能是下一包开头，保持 HEADER */ }
                else -> { syncMisses++; state = SYNC }
            }
            else -> {
                body[off++] = b.toByte()
                if (off >= 9) {
                    state = SYNC
                    packets++
                    val x = (body[0].toInt() and 0xFF) or ((body[1].toInt() and 0xFF) shl 8) or
                            ((body[2].toInt() and 0xFF) shl 16) or (body[3].toInt() shl 24)
                    val y = (body[4].toInt() and 0xFF) or ((body[5].toInt() and 0xFF) shl 8) or
                            ((body[6].toInt() and 0xFF) shl 16) or (body[7].toInt() shl 24)
                    val st = body[8].toInt() and 0xFF
                    onPacket(x, y, st and 0x01, (st shr 1) and 0x01)
                }
            }
        }
    }
}
