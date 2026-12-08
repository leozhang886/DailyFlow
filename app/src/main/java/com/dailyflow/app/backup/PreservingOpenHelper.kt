package com.dailyflow.app.backup

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import android.database.sqlite.SQLiteDatabase
import android.database.DatabaseErrorHandler
import java.io.File
import java.util.UUID

/** Android's default corruption callback may delete files. Recovery must preserve them. */
class PreservingOpenHelper : SupportSQLiteOpenHelper.Factory {
    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        val original = configuration.callback
        val callback = object : SupportSQLiteOpenHelper.Callback(original.version) {
            override fun onConfigure(db: SupportSQLiteDatabase) = original.onConfigure(db)
            override fun onCreate(db: SupportSQLiteDatabase) = original.onCreate(db)
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = original.onUpgrade(db, oldVersion, newVersion)
            override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = original.onDowngrade(db, oldVersion, newVersion)
            override fun onOpen(db: SupportSQLiteDatabase) = original.onOpen(db)
            override fun onCorruption(db: SupportSQLiteDatabase) { /* Preserve original files. Never delegate to file-deleting recovery. */ }
        }
        val safe = SupportSQLiteOpenHelper.Configuration.builder(configuration.context).name(configuration.name).callback(callback)
            .noBackupDirectory(configuration.useNoBackupDirectory).allowDataLossOnRecovery(false).build()
        val delegate = FrameworkSQLiteOpenHelperFactory().create(safe)
        return object : SupportSQLiteOpenHelper by delegate {
            private var checked = false
            @Synchronized private fun checkOriginal() {
                if (checked) return
                val name = configuration.name
                if (name != null) {
                    val originalFile = configuration.context.getDatabasePath(name)
                    if (originalFile.exists()) {
                        val header = ByteArray(16)
                        val size = originalFile.inputStream().use { it.read(header) }
                        requireBackup(size == 16 && header.contentEquals("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)), "数据库文件损坏，已停止打开；原件保持不变")
                        if (ActiveDatabase.validName(name)) preflight(originalFile, configuration.context)
                    } else requireBackup(listOf("-wal", "-shm", "-journal").none { File(originalFile.path + it).exists() }, "主库缺失，旁文件仍在；未创建空库")
                }
                checked = true
            }
            override val writableDatabase: SupportSQLiteDatabase get() { checkOriginal(); return delegate.writableDatabase }
            override val readableDatabase: SupportSQLiteDatabase get() { checkOriginal(); return delegate.readableDatabase }
        }
    }

    /** Integrity probes may modify WAL/SHM themselves, so probe a second copy only. */
    private fun preflight(database: File, context: android.content.Context) {
        val folder = File(context.filesDir, "data-rescue/preflight-${UUID.randomUUID().toString().replace("-", "")}")
        requireBackup(folder.mkdirs())
        val originals = listOf("", "-wal", "-shm", "-journal").map { File(database.path + it) }.filter { it.isFile }
        val hashes = originals.associate { it.name to BackupFormat.sha(it) }
        // A short cache basename also avoids native Windows SQLite MAX_PATH limits in host tests.
        val probeFile = File.createTempFile("dfprobe-", ".db", context.cacheDir).apply { requireBackup(delete()) }
        var healthy = false
        try {
            originals.forEach { original ->
                val seal = File(folder, original.name)
                original.inputStream().use { input -> java.io.FileOutputStream(seal).use { output -> input.copyTo(output); output.fd.sync() } }
                requireBackup(BackupFormat.sha(seal) == hashes[original.name] && BackupFormat.sha(original) == hashes[original.name], "数据库复制期间发生变化，已停止打开")
                seal.copyTo(File(probeFile.path + original.name.removePrefix(database.name)))
            }
            File(folder, "SHA256SUMS.txt").writeText(hashes.entries.joinToString("\n") { "${it.value}  ${it.key}" }, Charsets.UTF_8)
            val probe = SQLiteDatabase.openDatabase(probeFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE, DatabaseErrorHandler { })
            healthy = probe.use { db -> db.rawQuery("PRAGMA integrity_check", null).use { it.moveToFirst() && it.getString(0) == "ok" && !it.moveToNext() } }
            requireBackup(healthy, "数据库完整性检查失败；原件及封存副本已保留，请使用救援恢复")
        } catch (e: BackupFailure) { throw e }
        catch (_: Exception) { throw BackupFailure("数据库副本无法安全读取；原件及封存资料已保留，请使用救援恢复") }
        finally {
            if (healthy) {
                // Only this freshly-created, bounded folder is eligible for cleanup.
                originals.forEach { File(folder, it.name).delete() }
                File(folder, "SHA256SUMS.txt").delete(); folder.delete()
            }
            listOf("", "-wal", "-shm", "-journal").forEach { File(probeFile.path + it).delete() }
        }
    }
}
