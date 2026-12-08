package com.dailyflow.app.backup

import android.content.Context
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File

/** Switching to a verified new file never overwrites the damaged database. */
object ActiveDatabase {
    private fun pointer(context: Context) = AtomicFile(File(context.filesDir, "active-data.json"))
    fun validName(name: String) = name == "dailyflow.db" || name.matches(Regex("dailyflow-restored-[0-9a-f]{32}\\.db"))
    private fun verifyHeader(context: Context, name: String) {
        requireBackup(!DatabaseOpenSafety.permanentlyBlocked(context, name), DatabaseOpenSafety.blockMessage(context, name))
        FirstDatabaseInitialization.requireSelectable(context, name)
        val database = context.getDatabasePath(name)
        if (database.isFile) {
            val header = ByteArray(16); val size = database.inputStream().use { it.read(header) }
            requireBackup(size == 16 && header.contentEquals("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)), "当前数据文件无法安全打开，已停止创建或覆盖数据库")
        }
    }
    fun selectedName(context: Context): String {
        val file = pointer(context)
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) {
            val database = context.getDatabasePath("dailyflow.db")
            requireBackup(database.exists() || listOf("-wal", "-shm", "-journal").none { File(database.path + it).exists() }, "主库缺失但旁文件仍在，已停止创建空库")
            verifyHeader(context, "dailyflow.db"); return "dailyflow.db"
        }
        return try {
            requireBackup(file.baseFile.length() <= 4096 && File(file.baseFile.path + ".bak").length() <= 4096)
            val bytes = file.openRead().use { stream -> val content = stream.readBytes(); requireBackup(content.size <= 4096); content }
            val json = JSONObject(bytes.toString(Charsets.UTF_8)); requireBackup(json.length() == 2 && json.getInt("format") == 1)
            json.getString("name").also { requireBackup(validName(it) && context.getDatabasePath(it).isFile, "活动数据库记录无效；不会创建空库替代"); verifyHeader(context, it) }
        } catch (e: BackupFailure) { throw e } catch (_: Exception) { throw BackupFailure("活动数据库记录损坏；不会创建空库替代") }
    }
    internal fun activate(context: Context, name: String) {
        requireBackup(validName(name) && name != "dailyflow.db" && context.getDatabasePath(name).isFile)
        writeAtomic(pointer(context), JSONObject().put("format", 1).put("name", name).toString().toByteArray(Charsets.UTF_8))
    }
    fun rescuePending(context: Context) = File(context.filesDir, "data-rescue/request.json").exists() || File(context.filesDir, "data-rescue/request.json.bak").exists()
    internal fun writeAtomic(file: AtomicFile, bytes: ByteArray) {
        file.baseFile.parentFile?.mkdirs(); val out = file.startWrite()
        try { out.write(bytes); out.fd.sync(); file.finishWrite(out) } catch (e: Exception) { file.failWrite(out); throw e }
    }
}
