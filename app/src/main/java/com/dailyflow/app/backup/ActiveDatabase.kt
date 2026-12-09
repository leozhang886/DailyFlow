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
        requireBackup(!retired(context,name),"此数据库已作为恢复前原件保留，不能再次作为活动库打开")
        requireBackup(!DatabaseOpenSafety.permanentlyBlocked(context, name), DatabaseOpenSafety.blockMessage(context, name))
        FirstDatabaseInitialization.requireSelectable(context, name)
        val database = context.getDatabasePath(name)
        if (database.isFile) {
            val header = ByteArray(16); val size = database.inputStream().use { it.read(header) }
            requireBackup(size == 16 && header.contentEquals("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)), "当前数据文件无法安全打开，已停止创建或覆盖数据库")
        }
    }
    internal data class Selection(val name: String, val conflictSha256: String? = null) {
        fun json(): JSONObject = JSONObject().put("format", if (conflictSha256 == null) 1 else 2).put("name", name)
            .apply { conflictSha256?.let { put("conflictSha256", it) } }

        companion object {
            fun parse(json: JSONObject): Selection {
                val format = json.getInt("format")
                requireBackup(format == 1 && json.length() == 2 || format == 2 && json.length() == 3)
                val name = json.getString("name")
                val digest = if (format == 2) json.getString("conflictSha256") else null
                requireBackup(validName(name) && (digest == null || digest.matches(Regex("[0-9a-f]{64}"))))
                return Selection(name, digest)
            }
        }
    }

    private fun hasPointer(file: AtomicFile) = file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()

    // The provisional target may be invalid. Read its identity without authorizing its use.
    internal fun readSelection(context: Context): Selection {
        val file = pointer(context)
        if (!hasPointer(file)) return Selection("dailyflow.db")
        return try {
            requireBackup(file.baseFile.length() <= 4096 && File(file.baseFile.path + ".bak").length() <= 4096)
            val bytes = file.openRead().use { stream ->
                val content = stream.readBytes()
                requireBackup(content.size <= 4096)
                content
            }
            Selection.parse(JSONObject(bytes.toString(Charsets.UTF_8)))
        } catch (e: BackupFailure) { throw e }
        catch (_: Exception) { throw BackupFailure("活动数据库记录损坏；不会创建空库替代") }
    }

    internal fun verifyRetained(context: Context, selection: Selection) {
        requireBackup(validName(selection.name) && DatabaseFileLifecycle.regular(context.getDatabasePath(selection.name)),
            "活动数据库记录无效；不会创建空库替代")
        selection.conflictSha256?.let { ConflictPreservation.verifyBinding(context, selection.name, it) }
        verifyHeader(context, selection.name)
    }

    fun selectedName(context: Context): String {
        val selection = readSelection(context)
        val database = context.getDatabasePath(selection.name)
        if (!hasPointer(pointer(context)) && selection.name == "dailyflow.db" && !database.exists()) {
            requireBackup(DatabaseFileLifecycle.groupAbsent(database), "主库缺失但旁文件仍在，已停止创建空库")
            verifyHeader(context, selection.name)
        } else {
            verifyRetained(context, selection)
        }
        return selection.name
    }

    internal fun writeSelection(context: Context, selection: Selection) {
        requireBackup(validName(selection.name) && DatabaseFileLifecycle.regular(context.getDatabasePath(selection.name)))
        requireBackup(!retired(context, selection.name))
        writeAtomic(pointer(context), selection.json().toString().toByteArray(Charsets.UTF_8))
        requireBackup(readSelection(context) == selection, "活动数据库指针未能读回确认")
    }
    private fun retirement(context:Context,name:String)=File(context.filesDir,"backup-merge-retired/$name.json")
    internal fun retired(context:Context,name:String):Boolean {
        requireBackup(validName(name))
        val file=retirement(context,name)
        return listOf("",".bak",".new").any{DatabaseFileLifecycle.present(File(file.path+it))}
    }
    internal fun retire(context:Context,name:String,replacement:String) {
        requireBackup(validName(name) && validName(replacement) && name!=replacement)
        val expected=JSONObject().put("format",1).put("source",name).put("replacement",replacement).put("state","ORIGINAL_RETAINED")
        val file=retirement(context,name)
        val previous = File(file.path + ".bak")
        val draft = File(file.path + ".new")
        if (DatabaseFileLifecycle.present(file) || DatabaseFileLifecycle.present(previous)) {
            requireBackup(listOf(file, previous).filter(DatabaseFileLifecycle::present).all {
                DatabaseFileLifecycle.regular(it) && it.length() in 1..4096
            }, "原件归档记录无法确认，恢复计划保留")
            val actual = AtomicFile(file).openRead().use { JSONObject(it.readBytes().toString(Charsets.UTF_8)) }
            requireBackup(actual.toString() == expected.toString(), "原件归档记录不一致，恢复计划保留")
        } else {
            // A draft left by an interrupted atomic write is unpublished. Recreate the
            // same retirement record only from the caller's verified publication.
            requireBackup(DatabaseFileLifecycle.absent(draft) || DatabaseFileLifecycle.regular(draft))
            DatabaseFileLifecycle.write(file, expected)
        }
    }
    fun rescuePending(context: Context) = File(context.filesDir, "data-rescue/request.json").exists() || File(context.filesDir, "data-rescue/request.json.bak").exists()
    internal fun writeAtomic(file: AtomicFile, bytes: ByteArray) {
        file.baseFile.parentFile?.mkdirs(); val out = file.startWrite()
        try { out.write(bytes); out.fd.sync(); file.finishWrite(out) } catch (e: Exception) { file.failWrite(out); throw e }
    }
}
