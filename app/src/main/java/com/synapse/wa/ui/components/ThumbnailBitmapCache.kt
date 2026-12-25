package com.synapse.wa.ui.components

import android.graphics.Bitmap
import android.util.LruCache

/**
 * Bounded in-memory LRU cache for local media thumbnails.
 * Zero network I/O; strictly caches downsampled local Bitmaps up to 4 MB.
 */
object ThumbnailBitmapCache {
    private const val MAX_CACHE_BYTES = 4 * 1024 * 1024

    private val cache =
        object : LruCache<String, Bitmap>(MAX_CACHE_BYTES) {
            override fun sizeOf(
                key: String,
                value: Bitmap,
            ): Int = value.byteCount.coerceAtLeast(1)
        }

    fun get(key: String): Bitmap? = cache.get(key)

    fun put(
        key: String,
        bitmap: Bitmap,
    ) {
        if (bitmap.byteCount <= MAX_CACHE_BYTES / 2) {
            cache.put(key, bitmap)
        }
    }

    fun clear() {
        cache.evictAll()
    }
}
