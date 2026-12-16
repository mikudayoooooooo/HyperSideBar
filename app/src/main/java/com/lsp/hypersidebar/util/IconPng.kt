package com.lsp.hypersidebar.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.LruCache

/**
 * 随快捷方式保存的图标（base64 PNG，2026-12-16）解码入口。
 * 进程级 LruCache 避免列表/扇形每行重复解码；解码失败返回 null，由调用方走回退图标。
 */
object IconPng {
    private val cache = LruCache<String, Bitmap>(24)

    fun decode(base64: String?): Bitmap? {
        if (base64.isNullOrEmpty()) return null
        cache.get(base64)?.let { return it }
        val bmp = runCatching {
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull() ?: return null
        cache.put(base64, bmp)
        return bmp
    }
}
