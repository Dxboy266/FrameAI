package com.framecam.core

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore

/** 写入系统相册 Pictures/FrameCam（Android 10+ 的分区存储，不需要存储权限）。 */
object MediaSaver {
    fun saveJpeg(ctx: Context, bmp: Bitmap, name: String = "FrameCam_${System.currentTimeMillis()}", quality: Int = 95): Uri? {
        val r = ctx.contentResolver
        val cv = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "$name.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/FrameCam")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = r.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv) ?: return null
        try {
            val ok = r.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, quality, it) } ?: false
            if (!ok) error("JPEG 编码失败")
            cv.clear(); cv.put(MediaStore.Images.Media.IS_PENDING, 0)
            r.update(uri, cv, null, null)
            return uri
        } catch (e: Exception) {
            runCatching { r.delete(uri, null, null) }
            throw e
        }
    }
}
