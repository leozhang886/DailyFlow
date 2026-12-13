package com.dailyflow.app.backup

import com.dailyflow.app.BuildConfig

import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import androidx.room.withTransaction
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.SchemaContracts
import java.io.*
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import java.util.zip.ZipFile
import java.util.zip.CRC32
import kotlinx.coroutines.CancellationException

data class BackupManifest(val appVersion: String, val versionCode: Long, val createdAt: String, val counts: Map<String, Long>, val dataSha256: String, val backupFormatVersion: Int = 2, val databaseSchemaVersion: Int = 6, val conflictBundleSha256: String? = null) {
    val total get() = counts.values.sum()
}
data class UnpackedBackup(val manifest: BackupManifest, val data: File, val archiveSha256: String, val conflicts: File? = null)

/** Bounded UTF-8 streaming ZIP; never extracts an archive-provided path. */
object BackupFormat {
    const val VERSION = 6
    const val CONFLICT_VERSION = 7
    private val formatSchemas = mapOf(1 to 5, 2 to 6, 3 to 6, 4 to 7, 5 to 7, VERSION to 8, CONFLICT_VERSION to 8)
    internal fun supportsCalendarRuleWrites(schema: Int): Boolean =
        formatSchemas[VERSION] == schema && formatSchemas[CONFLICT_VERSION] == schema &&
            (1..5).map(formatSchemas::get) == listOf(5, 6, 6, 7, 7) &&
            BackupSchema.tablesFor(schema).map { it.name }.containsAll(
                listOf("recurrence_versions", "completed_occurrence_snapshots", "calendar_years",
                    "personal_day_overrides", "history_adjustment_events", "reminder_alarm"),
            )

    private fun requiresConflicts(format: Int) = format == 3 || format == 5 || format == CONFLICT_VERSION
    const val MAX_EXTENDED_ARCHIVE = 384L * 1024 * 1024
    const val LEGACY_MAX_ARCHIVE = 32L * 1024 * 1024
    const val LEGACY_MAX_DATA = 64L * 1024 * 1024
    const val MAX_ARCHIVE = 80L * 1024 * 1024
    const val MAX_DATA = 72L * 1024 * 1024
    const val MAX_ROWS = 200_000L
    const val MAX_STRING = 65_536
    val entryNames = setOf("manifest.json", "data.json", "checksums.sha256")
    val extendedEntryNames = entryNames + "conflicts.zip"
    fun sha(file: File): String = file.inputStream().use { digest(it) }
    fun digest(input: InputStream): String {
        val hash = MessageDigest.getInstance("SHA-256"); val buffer = ByteArray(16 * 1024)
        while (true) { val size = input.read(buffer); if (size < 0) break; hash.update(buffer, 0, size) }
        return hash.digest().joinToString("") { "%02x".format(it) }
    }
    fun copyBounded(input: InputStream, target: File, limit: Long = MAX_EXTENDED_ARCHIVE, checkCancel: () -> Unit = {}): Long {
        var count = 0L
        FileOutputStream(target).use { out ->
            val buffer = ByteArray(16 * 1024)
            while (true) { checkCancel(); val size = input.read(buffer); if (size < 0) break; count += size; requireBackup(count <= limit, "文件超过安全大小上限"); out.write(buffer, 0, size) }
            out.fd.sync()
        }
        return count
    }
    suspend fun snapshot(db: DailyFlowDatabase, data: File, checkCancel: () -> Unit = {}, progress: (String, Long) -> Unit = { _, _ -> }): Map<String, Long> = db.withTransaction {
        val sql = db.openHelper.writableDatabase; BackupSchema.checkDatabase(sql)
        requireBackup(sql.version == SchemaContracts.currentVersion, "当前库版本尚未完成升级")
        val counts = linkedMapOf<String, Long>(); var total = 0L
        LimitedOutput(data.outputStream(), MAX_DATA).buffered().writer(Charsets.UTF_8).use { stream -> JsonWriter(stream).use { w ->
            w.beginObject().name("tables").beginArray()
            for (table in BackupSchema.tables) {
                checkCancel(); w.beginObject().name("name").value(table.name).name("columns").beginArray(); table.columns.forEach { w.value(it.name) }; w.endArray().name("rows").beginArray()
                var rows = 0L
                sql.query(table.selectSql).use { c -> while (c.moveToNext()) {
                    checkCancel(); requireBackup(++total <= MAX_ROWS, "记录超过安全数量上限"); val row = table.read(c)
                    w.beginArray(); row.forEach { value -> when (value) { null -> w.nullValue(); is Long -> w.value(value); is String -> w.value(value); else -> throw BackupFailure("不支持的数据类型") } }; w.endArray(); rows++
                    if (rows % 100L == 0L) progress(table.name, total)
                } }
                counts[table.name] = rows; w.endArray().endObject(); progress(table.name, total)
            }
            w.endArray().endObject()
        } }
        requireBackup(data.length() <= MAX_DATA, "备份内容超过安全大小上限"); counts
    }
    fun pack(data: File, target: File, counts: Map<String, Long>, createdAt: Instant = Instant.now(), appVersion: String = BuildConfig.VERSION_NAME, versionCode: Long = BuildConfig.VERSION_CODE.toLong(), conflicts: File? = null): BackupManifest {
        requireBackup(data.length() <= MAX_DATA); requireBackup(counts.keys == BackupSchema.tables.map { it.name }.toSet())
        conflicts?.let(ConflictPreservation::validate)
        val m = BackupManifest(appVersion, versionCode, createdAt.toString(), counts, sha(data),
            if(conflicts==null) VERSION else CONFLICT_VERSION, SchemaContracts.currentVersion, conflicts?.let(::sha)); val manifest = manifestBytes(m)
        val manifestHash = ByteArrayInputStream(manifest).use(::digest)
        ZipOutputStream(BufferedOutputStream(FileOutputStream(target))).use { zip ->
            fun entry(name: String, body: (OutputStream) -> Unit) { zip.putNextEntry(ZipEntry(name).apply { time = 0 }); body(zip); zip.closeEntry() }
            entry("manifest.json") { it.write(manifest) }; entry("data.json") { out -> data.inputStream().use { it.copyTo(out, 16 * 1024) } }
            if(conflicts!=null) entry("conflicts.zip"){out->conflicts.inputStream().use{it.copyTo(out)}}
            entry("checksums.sha256") { it.write(("${m.dataSha256}  data.json\n$manifestHash  manifest.json\n" + (m.conflictBundleSha256?.let{"$it  conflicts.zip\n"} ?: "")).toByteArray(Charsets.UTF_8)) }
        }
        FileOutputStream(target, true).use { it.fd.sync() }
        requireBackup(target.length() <= if(conflicts==null) MAX_ARCHIVE else MAX_EXTENDED_ARCHIVE, "备份文件超过安全大小上限"); return m
    }
    fun unpack(archive: File, directory: File, checkCancel: () -> Unit = {}): UnpackedBackup = checked {
        requireBackup(archive.length() in 1..MAX_EXTENDED_ARCHIVE, "文件为空或超过安全大小上限"); requireBackup(!directory.exists() && directory.mkdirs())
        val central = linkedMapOf<String, ZipEntry>()
        ZipFile(archive).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement(); requireBackup(!entry.isDirectory && entry.name in extendedEntryNames && entry.name !in central && central.size < 4, "备份包含未知、重复或不安全的文件路径")
                val limit = when (entry.name) { "manifest.json" -> 32_768L; "checksums.sha256" -> 2048L; "conflicts.zip" -> ConflictPreservation.MAX_BUNDLE; else -> MAX_DATA }
                requireBackup(entry.size in 0..limit && entry.compressedSize in 0..MAX_EXTENDED_ARCHIVE && entry.crc >= 0, "备份文件大小或CRC信息无效")
                central[entry.name] = entry
            }
        }
        requireBackup((central.keys == entryNames || central.keys == extendedEntryNames), "备份缺少必要文件")
        val seen = mutableSetOf<String>(); var expanded = 0L
        ZipInputStream(BufferedInputStream(archive.inputStream())).use { zip ->
            while (true) {
                checkCancel(); val entry = zip.nextEntry ?: break
                requireBackup(!entry.isDirectory && entry.name in extendedEntryNames && seen.add(entry.name), "备份包含未知、重复或不安全的文件路径")
                val limit = when (entry.name) { "manifest.json" -> 32_768L; "checksums.sha256" -> 2048L; "conflicts.zip" -> ConflictPreservation.MAX_BUNDLE; else -> MAX_DATA }
                val length = copyBounded(zip, File(directory, entry.name), limit, checkCancel); expanded += length
                requireBackup(expanded <= MAX_DATA + ConflictPreservation.MAX_BUNDLE + 34_816L, "备份展开内容过大"); zip.closeEntry()
            }
        }
        requireBackup(seen == central.keys, "备份缺少必要文件")
        for ((name, entry) in central) {
            val file = File(directory, name); val crc = CRC32()
            file.inputStream().use { input -> val buffer = ByteArray(16 * 1024); while (true) { checkCancel(); val count = input.read(buffer); if (count < 0) break; crc.update(buffer, 0, count) } }
            requireBackup(file.length() == entry.size && crc.value == entry.crc, "ZIP大小或CRC校验失败")
        }
        val manifestFile = File(directory, "manifest.json"); val data = File(directory, "data.json"); val manifest = readManifest(manifestFile)
        if(manifest.backupFormatVersion==1) {
            requireBackup(archive.length()<=LEGACY_MAX_ARCHIVE,"旧版备份文件超过安全上限")
            requireBackup(data.length()<=LEGACY_MAX_DATA,"旧版备份内容超过安全上限")
        }
        requireBackup(manifest.dataSha256 == sha(data), "备份数据SHA-256校验失败")
        val conflicts=File(directory,"conflicts.zip").takeIf{it.exists()}
        requireBackup(requiresConflicts(manifest.backupFormatVersion)==(conflicts!=null))
        if(conflicts!=null) {requireBackup(sha(conflicts)==manifest.conflictBundleSha256);ConflictPreservation.validate(conflicts)}
        if(!requiresConflicts(manifest.backupFormatVersion)) requireBackup(archive.length()<=MAX_ARCHIVE)
        val expected = "${manifest.dataSha256}  data.json\n${sha(manifestFile)}  manifest.json\n" + (manifest.conflictBundleSha256?.let{"$it  conflicts.zip\n"} ?: "")
        requireBackup(File(directory, "checksums.sha256").readText(Charsets.UTF_8) == expected, "备份完整性校验失败")
        UnpackedBackup(manifest, data, sha(archive),conflicts)
    }
    fun readRows(data: File, expected: BackupManifest, checkCancel: () -> Unit = {}, row: (BackupTable, List<Any?>) -> Unit): Map<String, Long> = checked {
        val counts = linkedMapOf<String, Long>(); var total = 0L
        reader(data).use { r ->
            r.beginObject(); requireBackup(r.hasNext() && r.nextName() == "tables"); r.beginArray()
            for (table in BackupSchema.tablesFor(expected.databaseSchemaVersion)) {
                checkCancel(); requireBackup(r.hasNext()); r.beginObject(); requireBackup(r.nextName() == "name" && r.nextString() == table.name); requireBackup(r.nextName() == "columns"); r.beginArray()
                for (column in table.columns) requireBackup(r.hasNext() && r.nextString() == column.name)
                requireBackup(!r.hasNext()); r.endArray(); requireBackup(r.nextName() == "rows"); r.beginArray(); var count = 0L
                while (r.hasNext()) {
                    checkCancel(); requireBackup(++total <= MAX_ROWS, "记录超过安全数量上限"); r.beginArray()
                    val values = table.columns.map { column ->
                        requireBackup(r.hasNext())
                        if (r.peek() == JsonToken.NULL) { r.nextNull(); requireBackup(column.nullable); null }
                        else if (column.integer) { requireBackup(r.peek() == JsonToken.NUMBER); val value = r.nextString(); requireBackup(value.matches(Regex("-?(0|[1-9][0-9]*)"))); value.toLongOrNull() ?: throw BackupFailure("整数超出支持范围") }
                        else { requireBackup(r.peek() == JsonToken.STRING); r.nextString() }
                    }
                    requireBackup(!r.hasNext()); r.endArray(); table.validate(values); row(table, values); count++
                }
                r.endArray(); requireBackup(!r.hasNext()); r.endObject(); counts[table.name] = count
            }
            requireBackup(!r.hasNext()); r.endArray(); requireBackup(!r.hasNext()); r.endObject(); requireBackup(r.peek() == JsonToken.END_DOCUMENT)
        }
        requireBackup(counts == expected.counts, "数据记录数量与备份清单不一致"); counts
    }
    private fun manifestBytes(m: BackupManifest): ByteArray = StringWriter().also { text -> JsonWriter(text).use { w ->
        w.beginObject().name("backupFormatVersion").value(m.backupFormatVersion.toLong()).name("appVersion").value(m.appVersion).name("versionCode").value(m.versionCode).name("databaseSchemaVersion").value(m.databaseSchemaVersion.toLong()).name("createdAt").value(m.createdAt)
        w.name("description").value("DailyFlow全部用户表的逻辑快照；运行游标恢复时重建，不含系统句柄或缓存")
        w.name("recordCounts").beginObject(); m.counts.forEach { (name, count) -> w.name(name).value(count) }; w.endObject().name("dataSha256").value(m.dataSha256); if(m.conflictBundleSha256!=null)w.name("conflictBundleSha256").value(m.conflictBundleSha256);w.endObject()
    } }.toString().toByteArray(Charsets.UTF_8)
    internal fun readManifest(file: File): BackupManifest = reader(file).use { r ->
        fun number(): Long { requireBackup(r.peek() == JsonToken.NUMBER); val text = r.nextString(); requireBackup(text.matches(Regex("-?(0|[1-9][0-9]*)"))); return text.toLongOrNull() ?: throw BackupFailure("整数超出支持范围") }
        fun text(): String { requireBackup(r.peek() == JsonToken.STRING); return r.nextString() }
        val fields = mutableSetOf<String>(); var format = -1; var schema = -1; var app = ""; var code = -1L; var created = ""; var hash = ""; var conflictHash:String?=null; val counts = linkedMapOf<String, Long>()
        r.beginObject(); while (r.hasNext()) { val key = r.nextName(); requireBackup(fields.add(key), "备份清单字段重复")
            when (key) {
                "backupFormatVersion" -> { val value = number(); requireBackup(value in 0..Int.MAX_VALUE.toLong()); format = value.toInt() }
                "databaseSchemaVersion" -> { val value = number(); requireBackup(value in 0..Int.MAX_VALUE.toLong()); schema = value.toInt() }
                "appVersion" -> app = text()
                "versionCode" -> code = number()
                "createdAt" -> created = text()
                "description" -> requireBackup(text().isNotBlank())
                "dataSha256" -> hash = text()
                "conflictBundleSha256" -> conflictHash = text()
                "recordCounts" -> { r.beginObject(); while (r.hasNext()) { val name = r.nextName(); requireBackup(name in BackupSchema.tables.map { it.name } && name !in counts); val count = number(); requireBackup(count in 0..MAX_ROWS); counts[name] = count }; r.endObject() }
                else -> throw BackupFailure("备份含未知关键字段")
            }
        }; r.endObject(); requireBackup(r.peek() == JsonToken.END_DOCUMENT)
        requireBackup(fields == (setOf("backupFormatVersion", "databaseSchemaVersion", "appVersion", "versionCode", "createdAt", "description", "dataSha256", "recordCounts") + if(requiresConflicts(format))setOf("conflictBundleSha256") else emptySet()))
        requireBackup(format in formatSchemas, "不支持此备份格式版本")
        requireBackup(formatSchemas[format] == schema, "不支持此数据库备份版本")
        requireBackup(app.isNotBlank() && app.length <= 100 && code > 0 && hash.matches(Regex("[0-9a-f]{64}")))
        Instant.parse(created); requireBackup(counts.keys == BackupSchema.tablesFor(schema).map { it.name }.toSet() && counts.values.sum() <= MAX_ROWS)
        requireBackup(conflictHash==null || conflictHash!!.matches(Regex("[0-9a-f]{64}")))
        BackupManifest(app, code, created, counts, hash, format, schema,conflictHash)
    }
    private fun reader(file: File): JsonReader {
        val decoder = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        return JsonReader(StringBoundReader(InputStreamReader(file.inputStream(), decoder))).apply { isLenient = false }
    }
    private class LimitedOutput(private val target: OutputStream, private val maximum: Long) : OutputStream() {
        private var count = 0L
        override fun write(value: Int) { requireBackup(++count <= maximum, "备份内容超过安全大小上限"); target.write(value) }
        override fun write(bytes: ByteArray, offset: Int, length: Int) { count += length; requireBackup(count <= maximum, "备份内容超过安全大小上限"); target.write(bytes, offset, length) }
        override fun flush() = target.flush()
        override fun close() = target.close()
    }
    /** Stops hostile single-string growth before JsonReader allocates an unbounded value. */
    private class StringBoundReader(private val source: Reader) : Reader() {
        private var quoted = false; private var escape = false; private var length = 0
        override fun read(chars: CharArray, offset: Int, count: Int): Int {
            val read = source.read(chars, offset, count)
            for (i in offset until offset + read.coerceAtLeast(0)) {
                val ch = chars[i]
                if (quoted) { length++; requireBackup(length <= MAX_STRING, "备份中的单条文本过长"); if (escape) escape = false else if (ch == '\\') escape = true else if (ch == '"') quoted = false }
                else if (ch == '"') { quoted = true; length = 0 }
            }; return read
        }
        override fun close() = source.close()
    }
    internal fun <T> checked(block: () -> T): T = try { block() } catch (e: BackupFailure) { throw e } catch (e: CancellationException) { throw e } catch (e: Exception) {
        if (BackupDiskSpace.isFull(e)) throw StorageSpaceFailure(BackupDiskSpace.BACKUP_MESSAGE)
        throw BackupFailure("备份读取或校验失败，数据未被替换")
    }
}
