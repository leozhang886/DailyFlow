package com.dailyflow.app.backup

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.security.MessageDigest

/** Every app-managed persistent Room connection owns the same lifetime lock for its path. */
internal class DatabaseLease private constructor(val identity: String, private val file: RandomAccessFile, private val lock: FileLock) : java.io.Closeable {
    fun requireHeld(context: Context, name: String) { requireBackup(lock.isValid && identity == key(context,name), "数据库连接未被安全协调") }
    override fun close() { try { lock.release() } finally { file.close() } }
    companion object {
        fun key(context: Context, name: String): String = MessageDigest.getInstance("SHA-256").digest(context.getDatabasePath(name).canonicalPath.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        fun acquire(context: Context, name: String): DatabaseLease {
            val directory = File(context.filesDir,"database-safety/locks").apply { requireBackup(isDirectory || mkdirs()) }
            val handle = RandomAccessFile(File(directory,"${key(context,name)}.lock"),"rw")
            try { return DatabaseLease(key(context,name),handle,handle.channel.tryLock() ?: throw BackupFailure("数据库仍有连接，未复制或打开原件；请关闭应用后重试")) }
            catch (e: Exception) { handle.close(); if (e is BackupFailure) throw e; throw BackupFailure("无法确认数据库已停止写入，原件保持不变") }
        }
    }
}
