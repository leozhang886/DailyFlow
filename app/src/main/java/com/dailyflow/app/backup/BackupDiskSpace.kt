package com.dailyflow.app.backup

import android.content.Context
import android.os.StatFs
import android.os.storage.StorageManager

internal class StorageSpaceFailure(message: String = BackupDiskSpace.OPEN_MESSAGE) : BackupFailure(message)

internal object BackupDiskSpace {
    const val RESERVE = 8L * 1024 * 1024
    const val OPEN_MESSAGE = "可用空间不足，暂时无法验证并打开任务数据库。原件和恢复资料已保留。请释放设备上的其他空间后重试。"
    const val CLOSE_MESSAGE = "空间不足，数据库关闭时未能确认完成。原件和恢复资料已保留。请释放空间后完全关闭应用，再重新打开以核对数据。"
    const val TASK_WRITE_MESSAGE = "空间不足，本次任务修改未完成。已有任务仍在，请释放空间后重试。"
    const val BACKUP_MESSAGE = "可用空间不足，备份或恢复未完成。当前数据和已保存的备份已保留，请释放空间后重试。"

    fun isFull(error: Throwable): Boolean = generateSequence(error) { it.cause?.takeIf { cause -> cause !== it } }.any {
        it is StorageSpaceFailure || it is android.database.sqlite.SQLiteFullException ||
            it is android.system.ErrnoException && it.errno == android.system.OsConstants.ENOSPC
    }

    fun requireAvailable(available: Long, required: Long) {
        if (available < required) throw StorageSpaceFailure()
    }

    // Includes a raw seal and a proof image. WalEvidence separately checks the actual replay image size.
    fun preflightRequired(files: List<java.io.File>): Long {
        val maxBytes = (Long.MAX_VALUE - RESERVE) / 2
        val raw = files.fold(0L) { total, file -> total + file.length().coerceAtMost(maxBytes - total) }
        return raw * 2 + RESERVE
    }
    fun available(context: Context): Long {
        val immediatelyFree = StatFs(context.filesDir.absolutePath).availableBytes.coerceAtLeast(0)
        return try {
            val manager = context.getSystemService(StorageManager::class.java)
            minOf(immediatelyFree, manager.getAllocatableBytes(manager.getUuidForPath(context.filesDir)).coerceAtLeast(0))
        } catch (_: Exception) { immediatelyFree }
    }
}
