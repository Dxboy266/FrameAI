package com.frameai.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.runtime.DisposableEffect
import com.frameai.capture.AssistantService
import com.frameai.capture.ProjectionRequestActivity
import com.frameai.core.OverlayMode
import com.frameai.core.Prefs

class MainActivity : ComponentActivity() {

    private val notifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.action == ACTION_QUICK_START) { startAssistant(); finish(); return }
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent { FrameTheme { Home() } }
    }

    private fun startAssistant() = startActivity(Intent(this, ProjectionRequestActivity::class.java))

    private fun pinShortcut() {
        val sm = getSystemService(ShortcutManager::class.java) ?: return
        if (!sm.isRequestPinShortcutSupported) return
        val info = ShortcutInfo.Builder(this, "pin_quick_start")
            .setShortLabel("AI 摄影助手")
            .setIcon(Icon.createWithResource(this, com.frameai.R.mipmap.ic_launcher))
            .setIntent(Intent(this, MainActivity::class.java).setAction(ACTION_QUICK_START))
            .build()
        sm.requestPinShortcut(info, null)
    }

    @OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
    @Composable
    private fun Home() {
        val ctx = LocalContext.current
        val prefs = remember { Prefs(ctx) }
        val running by AssistantService.running.collectAsState()
        val diag by AssistantService.diag.collectAsState()
        var overlayOk by remember { mutableStateOf(Settings.canDrawOverlays(ctx)) }
        var mode by remember { mutableIntStateOf(prefs.mode.ordinal) }
        var haptics by remember { mutableStateOf(prefs.haptics) }
        val owner = LocalLifecycleOwner.current
        DisposableEffect(owner) {
            val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) overlayOk = Settings.canDrawOverlays(ctx) }
            owner.lifecycle.addObserver(obs)
            onDispose { owner.lifecycle.removeObserver(obs) }
        }
        val cameraPkg = remember { ProjectionRequestActivity.cameraPackage(ctx) ?: "未找到" }

        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Spacer(Modifier.height(24.dp))
                Text("取景", fontSize = 34.sp, fontWeight = FontWeight.SemiBold)
                Text("AI 构图引导、胶片滤镜与二次构图；也可以直接在系统原生相机上给出构图建议，保留原生相机的夜景、人像等算法。",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))

                if (!running) {
                    Button(onClick = { startAssistant() }, enabled = overlayOk, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                        Text("开启 AI 摄影助手", fontSize = 16.sp)
                    }
                } else {
                    Button(onClick = { ProjectionRequestActivity.openCamera(ctx) }, modifier = Modifier.fillMaxWidth().height(52.dp)) { Text("回到相机", fontSize = 16.sp) }
                    OutlinedButton(onClick = { startService(Intent(ctx, AssistantService::class.java).setAction(AssistantService.ACTION_STOP)) },
                        modifier = Modifier.fillMaxWidth()) { Text("停止助手") }
                }
                Text("授权时请选择「单个应用」→「相机」：只有相机画面会被分析，悬浮引导也不会被重复采集。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

                HorizontalDivider()
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("显示在其他应用上层")
                        Text(if (overlayOk) "已允许" else "未允许：无法在相机上绘制引导", style = MaterialTheme.typography.bodySmall,
                            color = if (overlayOk) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                    }
                    if (!overlayOk) TextButton(onClick = {
                        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                    }) { Text("去允许") }
                }
                Text("快捷开关：下拉控制中心 → 编辑 → 添加「AI 摄影助手」", style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { pinShortcut() }) { Text("添加桌面快捷方式") }

                HorizontalDivider()
                Text("引导样式")
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    OverlayMode.entries.forEachIndexed { i, m ->
                        SegmentedButton(selected = mode == i, onClick = { mode = i; prefs.mode = m },
                            shape = SegmentedButtonDefaults.itemShape(i, OverlayMode.entries.size)) { Text(m.zh) }
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("对齐时轻震动", Modifier.weight(1f))
                    Switch(checked = haptics, onCheckedChange = { haptics = it; prefs.haptics = it })
                }

                HorizontalDivider()
                Button(onClick = { startActivity(Intent(ctx, com.frameai.camera.CameraActivity::class.java)) }, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                    Text("AI 相机（App 内拍摄 · 实时引导 · 胶片滤镜）")
                }
                OutlinedButton(onClick = { startActivity(Intent(ctx, AnalyzeImageActivity::class.java)) }, modifier = Modifier.fillMaxWidth()) {
                    Text("分析照片 / 二次构图")
                }

                HorizontalDivider()
                Text("诊断", fontWeight = FontWeight.Medium)
                val lines = listOf(
                    "设备 ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
                    "系统相机 $cameraPkg",
                    "单应用共享 ${if (Build.VERSION.SDK_INT >= 34) "系统支持" else "需 Android 14+"}",
                    "助手状态 ${diag.state}${if (running) " · 运行中" else ""}",
                    "模型 ${diag.delegate.ifEmpty { "-" }}",
                    "推理 ${diag.inferMs} ms · 推荐 ${diag.recoMs} ms · ${"%.1f".format(diag.fps)} fps · 已分析 ${diag.frames} 帧",
                    "采集 ${diag.captureW}×${diag.captureH} · 分析 ${diag.inputW}×${diag.inputH} · 画幅 ${diag.preview.ifEmpty { "-" }}",
                ) + listOfNotNull(diag.error?.let { "错误 $it" }, diag.degrade.takeIf { it.isNotEmpty() })
                lines.forEach { Text(it, fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                Text("画面只在本机内存中分析，不保存、不上传。", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(24.dp))
            }
        }
    }

    companion object { const val ACTION_QUICK_START = "com.frameai.QUICK_START" }
}

@Composable
fun FrameTheme(content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val dark = isSystemInDarkTheme()
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 && dark -> dynamicDarkColorScheme(ctx)
        Build.VERSION.SDK_INT >= 31 -> dynamicLightColorScheme(ctx)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
