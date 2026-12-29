package com.frameai.core

import android.content.Context

enum class OverlayMode(val zh: String) { MINIMAL("极简"), STANDARD("标准"), DEBUG("调试") }

class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("frameai", Context.MODE_PRIVATE)
    var mode: OverlayMode
        get() = runCatching { OverlayMode.valueOf(sp.getString("mode", OverlayMode.STANDARD.name)!!) }.getOrDefault(OverlayMode.STANDARD)
        set(v) = sp.edit().putString("mode", v.name).apply()
    var haptics: Boolean
        get() = sp.getBoolean("haptics", true)
        set(v) = sp.edit().putBoolean("haptics", v).apply()
    var showThumbnail: Boolean
        get() = sp.getBoolean("thumb", true)
        set(v) = sp.edit().putBoolean("thumb", v).apply()
}
