package com.yourapp.linux

import android.content.Context
import java.io.File
import java.io.RandomAccessFile

object VmSettings {
    private const val PREFS = "vm_settings"

    // ── Memory ────────────────────────────────────────────────────────────────
    val MEMORY_OPTIONS_MB = longArrayOf(1024, 2048, 4096, 6144, 8192)
    val MEMORY_LABELS     = arrayOf("1 GB", "2 GB", "4 GB", "6 GB", "8 GB")
    const val DEFAULT_MEMORY_MB = 4096L

    fun getMemoryMb(ctx: Context): Long =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong("memory_mb", DEFAULT_MEMORY_MB)

    fun setMemoryMb(ctx: Context, mb: Long) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putLong("memory_mb", mb).apply()

    // ── Storage ───────────────────────────────────────────────────────────────
    fun getStorageSizeGb(ctx: Context): Float {
        val f = ImageSetup.rootfsFile(ctx)
        return if (f.exists()) f.length().toFloat() / (1024 * 1024 * 1024) else 0f
    }

    /**
     * Expand root_part to [newSizeGb] GB.
     * Only larger sizes are accepted; returns true on success.
     */
    fun expandStorage(ctx: Context, newSizeGb: Int): Boolean {
        val file = ImageSetup.rootfsFile(ctx)
        if (!file.exists()) return false
        val newBytes = newSizeGb.toLong() * 1024L * 1024L * 1024L
        if (newBytes <= file.length()) return false          // only expand
        return try {
            RandomAccessFile(file, "rw").use { it.setLength(newBytes) }
            true
        } catch (_: Exception) { false }
    }
}
