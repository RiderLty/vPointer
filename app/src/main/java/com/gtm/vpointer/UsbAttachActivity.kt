package com.gtm.vpointer

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.core.content.ContextCompat

/**
 * 开发板 USB 直连接口插入时由系统拉起（manifest 里 USB_DEVICE_ATTACHED + device_filter，
 * 只匹配 vendor 接口 class 0xFF / 0x56 / 0x50；开发板没打开「USB 直连」时没有这个接口，
 * 普通插拔不会触发这里）。
 *
 * 必须是 Activity：系统挑「默认处理应用」只解析 Activity 的 metadata，用户在授权框勾选
 * 「始终允许」后，之后每次插入系统会先授权再启动它，不再弹窗。
 *
 * 无界面：确保 PointerService 在跑并让它重连 USB，然后立即结束。
 */
class UsbAttachActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val overlayOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
        if (overlayOk) {
            // 系统因 USB 插入启动的 Activity 处于前台，此时允许启动前台服务
            val svc = Intent(this, PointerService::class.java)
                .setAction(PointerService.ACTION_USB_ATTACHED)
            ContextCompat.startForegroundService(this, svc)
        } else {
            // 还没授予悬浮窗权限：交给主界面走正常的授权与启动流程
            startActivity(Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        finish()   // Theme.NoDisplay 必须在 onResume 之前结束
    }
}
