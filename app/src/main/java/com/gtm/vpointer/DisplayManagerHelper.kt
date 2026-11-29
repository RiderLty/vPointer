package com.gtm.vpointer

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display

data class DisplayInfo(
    val displayId: Int,
    val name: String,
    val width: Int,
    val height: Int,
    val isInternal: Boolean,
    val state: Int,
    val densityDpi: Int,
    val refreshRate: Float
)

class DisplayManagerHelper(private val context: Context) {

    private companion object {
        private const val TAG = "DisplayManagerHelper"

        // android.view.Display 的 @hide 常量（@TestApi/@UnsupportedAppUsage），
        // 公开 SDK 里没有，此处用字面值。
        private const val TYPE_OVERLAY = 4
        private const val TYPE_VIRTUAL = 5
    }

    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private var listener: DisplayManager.DisplayListener? = null

    /**
     * 列出可用于光标渲染的显示器：内置屏 + 带 FLAG_PRESENTATION 的屏。
     *
     * 注意：Display.getType() 不是公开 SDK API（android.jar 里没有，直接调用
     * 编译报 Unresolved reference），运行时只能反射（见 displayType()）。
     * 先用公开的 FLAG_PRESENTATION 标志（API 17+）粗筛：HDMI/DP/无线投屏等
     * 真实外接屏都带（Presentation 能在其上渲染的前提），再用 isPhysicalDisplay()
     * 剔除同样带该标志的录屏虚拟屏。
     *
     * 另一个平台陷阱：系统录屏创建的私有（private）虚拟显示器不会出现在
     * getDisplays() 里，但 DisplayListener 的 onDisplayAdded 照常回调——所以
     * 判定外接屏接入必须走本枚举复查，不能只看回调的 displayId 是否非默认屏，
     * 否则系统录屏会"不显示在列表里却触发方向恒为 0"。
     *
     * 还有一个陷阱：第三方录屏/投屏 app（如 MediaProjection 采集类）创建的
     * 虚拟屏同样能携带 FLAG_PRESENTATION（实测 TB322FC 上 com.example.ndiscreensender
     * 创建的 "VortexVisualCapture" 虚拟屏就带该标志），单靠 flag 无法区分。
     * 物理屏判定见 isPhysicalDisplay()：getDeviceProductInfo() 只做正向判定，
     * 不能因为 null 就认定虚拟屏——实测 TB322FC 的 HDMI 物理屏该字段就是 null。
     */
    fun getAllDisplays(): List<DisplayInfo> {
        return displayManager.displays
            .filter { display ->
                val isDefault = display.displayId == Display.DEFAULT_DISPLAY
                val isPresentation = (display.flags and Display.FLAG_PRESENTATION) != 0
                val keep = isDefault || (isPresentation && isPhysicalDisplay(display))
                if (!keep && isPresentation) {
                    Log.d(
                        TAG,
                        "Skip non-physical display: id=${display.displayId}, " +
                            "name=${display.name}, type=${displayType(display)}, " +
                            "modes=${display.supportedModes.size}"
                    )
                }
                keep
            }
            .map { display ->
                val mode = display.mode
                val metrics = DisplayMetrics()
                @Suppress("DEPRECATION")
                display.getRealMetrics(metrics)
                DisplayInfo(
                    displayId = display.displayId,
                    name = display.name ?: "Unknown Display",
                    width = mode.physicalWidth,
                    height = mode.physicalHeight,
                    isInternal = display.displayId == Display.DEFAULT_DISPLAY,
                    state = display.state,
                    densityDpi = metrics.densityDpi,
                    refreshRate = display.refreshRate
                )
            }
    }

    /**
     * 物理屏判定，三步逐级放宽：
     *
     * 1. API 31+ 的 getDeviceProductInfo()：物理屏有 EDID 派生的产品信息。
     *    只能正向使用：**非 null 即物理屏，但 null 不等于虚拟屏**——实测
     *    TB322FC 的 HDMI 物理屏（dumpsys display 中 type=EXTERNAL、
     *    touch=EXTERNAL）deviceProductInfo 就是 null，用 null 反推会把真
     *    外接屏误杀。
     * 2. 反射 Display.getType()（@UnsupportedAppUsage，属 unsupported 灰名单，
     *    反射可用）：TYPE_VIRTUAL(5)/TYPE_OVERLAY(4) 是虚拟屏；INTERNAL/
     *    EXTERNAL/WIFI 等按物理外接屏处理，TYPE_UNKNOWN 也从宽放行。
     * 3. 反射被 ROM 拦截时退回公开 API：MediaProjection/OverlayDisplay
     *    创建的虚拟屏恒只有一个显示模式，物理屏通常由 EDID 枚举出多个模式。
     */
    private fun isPhysicalDisplay(display: Display): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && display.deviceProductInfo != null) {
            return true
        }

        val type = displayType(display)
        if (type != null) {
            return type != TYPE_VIRTUAL && type != TYPE_OVERLAY
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return display.supportedModes.size > 1
        }
        // API < 31 且反射不可用：保持旧的保守行为，避免误杀真外接屏。
        return true
    }

    /**
     * 反射读取 Display.getType()。该方法是 @UnsupportedAppUsage 的 unsupported
     * 灰名单成员，正常 ROM 上反射可用（会打一条 hiddenapi 警告日志）；被 ROM
     * 拦截时返回 null，由调用方兜底。拦截可能抛 Error 而非 Exception，故捕获
     * Throwable。
     */
    private fun displayType(display: Display): Int? {
        return try {
            display.javaClass.getMethod("getType").invoke(display) as? Int
        } catch (t: Throwable) {
            null
        }
    }

    fun getDisplayById(displayId: Int): Display? {
        return displayManager.getDisplay(displayId)
    }

    fun registerDisplayListener(onChanged: () -> Unit) {
        listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {
                onChanged()
            }

            override fun onDisplayRemoved(displayId: Int) {
                onChanged()
            }

            override fun onDisplayChanged(displayId: Int) {
                onChanged()
            }
        }
        displayManager.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
    }

    fun unregisterDisplayListener() {
        listener?.let {
            displayManager.unregisterDisplayListener(it)
            listener = null
        }
    }
}
