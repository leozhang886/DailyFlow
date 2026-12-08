package com.dailyflow.app.backup

import android.content.Context
import android.os.StatFs
import android.os.storage.StorageManager

internal object BackupDiskSpace {
    fun available(context: Context): Long {
        val immediatelyFree = StatFs(context.filesDir.absolutePath).availableBytes.coerceAtLeast(0)
        return try {
            val manager = context.getSystemService(StorageManager::class.java)
            minOf(immediatelyFree, manager.getAllocatableBytes(manager.getUuidForPath(context.filesDir)).coerceAtLeast(0))
        } catch (_: Exception) { immediatelyFree }
    }
}
