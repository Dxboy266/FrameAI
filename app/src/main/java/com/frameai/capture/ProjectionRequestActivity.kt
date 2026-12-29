package com.frameai.capture

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.widget.Toast

/**
 * 无界面的授权入口（快捷开关 / 桌面快捷方式 / 主界面都走这里）：
 * 1. 检查悬浮窗权限 → 2. 系统屏幕共享授权（Android 14+ 可选“单个应用”）→
 * 3. 以 mediaProjection 类型启动前台服务 → 4. 打开系统原生相机。
 * 每次会话都需要重新授权（系统规定授权令牌只能使用一次）。
 */
class ProjectionRequestActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (AssistantService.running.value) {
            openCamera(this); finish(); return
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请允许“取景”显示在其他应用上层，用于在相机上绘制构图引导", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            finish(); return
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val intent = if (Build.VERSION.SDK_INT >= 34)
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForUserChoice())
        else mpm.createScreenCaptureIntent()
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ)
    }

    @Deprecated("Activity API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ) return
        if (resultCode != RESULT_OK || data == null) {
            Toast.makeText(this, "未获得屏幕共享授权，AI 助手无法看到取景画面", Toast.LENGTH_LONG).show()
            finish(); return
        }
        val svc = Intent(this, AssistantService::class.java)
            .setAction(AssistantService.ACTION_START)
            .putExtra(AssistantService.EXTRA_CODE, resultCode)
            .putExtra(AssistantService.EXTRA_DATA, data)
        startForegroundService(svc)
        // 单应用共享时系统会自动把被选中的应用切到前台；全屏共享时由我们打开相机
        window.decorView.postDelayed({ openCamera(this); finish() }, 350)
    }

    companion object {
        private const val REQ = 7101

        fun cameraIntent() = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)

        fun openCamera(ctx: Context) {
            try { ctx.startActivity(cameraIntent()) } catch (e: ActivityNotFoundException) {
                Toast.makeText(ctx, "未找到系统相机", Toast.LENGTH_SHORT).show()
            }
        }

        fun cameraPackage(ctx: Context): String? =
            ctx.packageManager.resolveActivity(cameraIntent(), 0)?.activityInfo?.packageName
    }
}
