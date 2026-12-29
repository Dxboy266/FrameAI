package com.frameai.ui

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.frameai.R
import com.frameai.capture.AssistantService
import com.frameai.capture.ProjectionRequestActivity

/** 控制中心“AI 摄影助手”快捷开关：未运行 → 授权并打开原生相机；运行中 → 停止。 */
class AssistantTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        val on = AssistantService.running.value
        qsTile?.apply {
            state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = getString(R.string.tile_label)
            subtitle = if (on) "运行中" else "点按开启"
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        if (AssistantService.running.value) {
            startService(Intent(this, AssistantService::class.java).setAction(AssistantService.ACTION_STOP))
            qsTile?.apply { state = Tile.STATE_INACTIVE; subtitle = "点按开启"; updateTile() }
            return
        }
        if (isLocked) unlockAndRun { launch() } else launch()
    }

    private fun launch() {
        val i = Intent(this, ProjectionRequestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        } else {
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(i)
        }
    }
}
