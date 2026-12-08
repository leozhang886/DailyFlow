package com.dailyflow.app.backup

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

data class PreservedConflict(val id:String,val scope:String,val reason:String,val createdAt:String,val currentSource:String,val incomingSource:String)

/** Non-active evidence. No rows from this store are ever passed to a task DAO. */
internal object ConflictPreservation {
    const val MAX_BUNDLE = 256L * 1024 * 1024
    private const val MAX_INDEX = 4L * 1024 * 1024
    private val hash = Regex("[0-9a-f]{64}")
    private val blob = Regex("[0-9a-f]{64}\\.(data|manifest)\\.json")
    private fun store(context: Context, name: String) = File(context.filesDir, "backup-conflicts/$name.zip")

    fun active(context: Context, name: String?): File? {
        // Only managed active names can carry a pointer-bound store. Standalone verified
        // databases can still be exported; restore separately requires a managed source identity.
        if(name==null || !ActiveDatabase.validName(name))return null
        // Existing open handles must not silently export an incomplete backup if the bound store vanished.
        requireBackup(ActiveDatabase.selectedName(context)==name,"活动数据库身份已变化")
        val file = store(context, name)
        if (!DatabaseFileLifecycle.present(file)) return null
        requireBackup(DatabaseFileLifecycle.regular(file), "冲突仓文件类型无效")
        return file
    }

    fun install(context: Context, name: String, bundle: File?, expected: String?, fault: (String) -> Unit) {
        requireBackup(ActiveDatabase.validName(name))
        verifyAttachment(bundle, expected)
        if (bundle == null) {
            verifyPublicationBinding(context, name, expected)
            return
        }
        val digest = requireNotNull(expected)
        validate(bundle)
        val target = store(context, name)
        val directory = requireNotNull(target.parentFile)
        requireBackup(directory.isDirectory || directory.mkdirs())
        if (!DatabaseFileLifecycle.present(target)) {
            val partial = File.createTempFile("conflict-install-", ".partial", directory)
            fault("attachment-staging-started")
            bundle.inputStream().use { BackupFormat.copyBounded(it, partial, MAX_BUNDLE) }
            FileOutputStream(partial, true).use { it.fd.sync() }
            verifyAttachment(partial, digest)
            fault("attachment-staging-verified")
            verifyAttachment(partial, digest)
            requireBackup(DatabaseFileLifecycle.absent(target) && partial.renameTo(target), "冲突仓无法安全发布")
        }
        verifyPublicationBinding(context, name, digest)
    }

    internal fun verifyAttachment(file: File?, expected: String?) {
        if (expected == null) requireBackup(file == null, "恢复输入包含未声明的冲突附件")
        else requireBackup(expected.matches(hash) && file != null && DatabaseFileLifecycle.regular(file) &&
            BackupFormat.sha(file) == expected, "恢复冲突附件与已验证哈希不一致，恢复计划已保留")
    }

    internal fun verifyPublicationBinding(context: Context, name: String, expected: String?) {
        if (expected == null) requireBackup(DatabaseFileLifecycle.absent(store(context, name)), "新库存在未声明的冲突附件")
        else verifyBinding(context, name, expected)
    }

    fun verifyBinding(context: Context, name: String, expected: String) {
        requireBackup(hash.matches(expected))
        val file = store(context, name)
        requireBackup(DatabaseFileLifecycle.regular(file) && BackupFormat.sha(file) == expected, "冲突仓缺失或校验失败，未打开活动库")
    }

    /** Fixed leaf paths, bounded expansion, content addressed source bytes, no nested archives. */
    fun validate(bundle: File): JSONArray {
        requireBackup(DatabaseFileLifecycle.regular(bundle) && bundle.length() in 1..MAX_BUNDLE)
        ZipFile(bundle).use { zip ->
            val names = mutableSetOf<String>(); var expanded = 0L
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                requireBackup(!e.isDirectory && names.add(e.name) && (e.name == "index.json" || blob.matches(e.name)))
                requireBackup(names.size <= 257 && e.size in 0..(if(e.name=="index.json") MAX_INDEX else BackupFormat.MAX_DATA))
                expanded += e.size; requireBackup(expanded <= MAX_BUNDLE)
                val digest = java.security.MessageDigest.getInstance("SHA-256"); val crc = java.util.zip.CRC32(); var size = 0L
                zip.getInputStream(e).use { input -> val b=ByteArray(16384); while(true) { val n=input.read(b); if(n<0)break;size+=n;requireBackup(size<=e.size);digest.update(b,0,n);crc.update(b,0,n) } }
                requireBackup(size==e.size && crc.value==e.crc)
                if(e.name!="index.json") requireBackup(digest.digest().joinToString(""){"%02x".format(it)}==e.name.substringBefore('.'))
            }
            requireBackup("index.json" in names)
            val index=JSONObject(zip.getInputStream(zip.getEntry("index.json")).bufferedReader(Charsets.UTF_8).use{it.readText()})
            requireBackup(index.length()==2 && index.getInt("format")==1)
            val records=index.getJSONArray("records");requireBackup(records.length() in 1..10000)
            val ids=mutableSetOf<String>();val used=mutableSetOf("index.json")
            for(i in 0 until records.length()) {
                val r=records.getJSONObject(i)
                requireBackup(r.length()==8 && hash.matches(r.getString("id")) && ids.add(r.getString("id")))
                requireBackup(r.getString("state")=="UNRESOLVED" && r.getString("policy")=="CURRENT_ACTIVE_INCOMING_ISOLATED")
                requireBackup(r.getString("scope").length in 1..1000 && r.getString("reason").length in 1..1000)
                Instant.parse(r.getString("createdAt"))
                for(side in listOf("current","incoming")) {
                    val s=r.getJSONObject(side);requireBackup(s.length()==2)
                    for(field in listOf("data","manifest")) {
                        val name=s.getString(field);requireBackup(blob.matches(name) && name.endsWith(".$field.json") && name in names);used.add(name)
                    }
                }
            }
            requireBackup(used==names,"冲突仓含未登记或遗漏的原始内容")
            // Validate raw source schemas/rows as well as byte hashes, in disposable copies only.
            val temporary=File.createTempFile("df-conflict-", ".json", bundle.parentFile)
            try {
                val checked=mutableSetOf<String>()
                for(i in 0 until records.length()) for(side in listOf("current","incoming")) {
                    val s=records.getJSONObject(i).getJSONObject(side)
                    if(!checked.add(s.toString()))continue
                    zip.getInputStream(zip.getEntry(s.getString("manifest"))).use { BackupFormat.copyBounded(it,temporary,32768) }
                    val manifest=BackupFormat.readManifest(temporary)
                    zip.getInputStream(zip.getEntry(s.getString("data"))).use { BackupFormat.copyBounded(it,temporary,BackupFormat.MAX_DATA) }
                    requireBackup(BackupFormat.sha(temporary)==manifest.dataSha256)
                    BackupFormat.readRows(temporary,manifest){_,_->}
                }
            } finally { temporary.delete() }
            return records
        }
    }

    class Builder(private val folder: File, previous: List<File>, private val now: Instant) {
        private val records=linkedMapOf<String,JSONObject>()
        private val blobs=linkedMapOf<String,File>()
        init {
            requireBackup(folder.mkdirs())
            previous.forEach { source ->
                val entries=validate(source)
                ZipFile(source).use { zip -> zip.entries().asSequence().filter{it.name!="index.json"}.forEach { e ->
                    if(e.name !in blobs) { val f=File(folder,e.name);zip.getInputStream(e).use{BackupFormat.copyBounded(it,f,BackupFormat.MAX_DATA)};blobs[e.name]=f }
                } }
                for(i in 0 until entries.length()) {val r=entries.getJSONObject(i);val old=records.putIfAbsent(r.getString("id"),r);requireBackup(old==null || old.toString()==r.toString())}
            }
        }
        fun source(data: File, manifest: File): JSONObject {
            val result=JSONObject()
            for((kind,file) in listOf("data" to data,"manifest" to manifest)) {
                val name="${BackupFormat.sha(file)}.$kind.json"
                if(name !in blobs) {val target=File(folder,name);file.inputStream().use{BackupFormat.copyBounded(it,target,BackupFormat.MAX_DATA)};blobs[name]=target}
                result.put(kind,name)
            }
            return result
        }
        private data class Pending(val scope: String, val reason: String, val current: JSONObject, val incoming: JSONObject)
        private data class LogicalConflict(
            val scope: String, val reason: String, val incomingSource: String,
            val currentContent: String?, val incomingContent: String?
        )
        private data class SourceContent(
            val rowsByScope: Map<String, String>,
            val datasetYears: Map<String, String>
        )
        private val proposed = mutableListOf<Pending>()

        fun conflict(scope: String, reason: String, current: JSONObject, incoming: JSONObject) {
            requireBackup(proposed.size < 10000, "冲突条目超过安全上限")
            proposed.add(Pending(scope, reason, current, incoming))
        }

        /** Only business rows addressed by a conflict participate in its logical identity. */
        private fun sourceContent(source: JSONObject, scopes: Set<String>): SourceContent {
            val data = blobs.getValue(source.getString("data"))
            val manifest = BackupFormat.readManifest(blobs.getValue(source.getString("manifest")))
            val grouped = mutableMapOf<String, MutableList<ByteArray>>()
            val datasetYears = mutableMapOf<String, String>()
            val yearFingerprintsNeeded = scopes.any { it.startsWith("calendar_years:") }
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            BackupFormat.readRows(data, manifest) { table, row ->
                val scope = when (table.name) {
                    "categories" -> "categories:${row[0]}"
                    "calendar_datasets" -> {
                        if (yearFingerprintsNeeded) datasetYears[row[0] as String] = "${row[1]}:${row[2]}"
                        "calendar_datasets:${row[0]}"
                    }
                    "calendar_days" -> "calendar_datasets:${row[0]}"
                    "calendar_years" -> "year:${row[0]}:${row[1]}"
                    "personal_day_overrides" -> "personal_day_overrides:${row[0]}:${row[1]}"
                    "history_adjustment_events" -> "history_adjustment_events:${row[0]}"
                    "reminder_deliveries" -> "tasks:${row[0]}"
                    "reminder_alarm" -> null
                    else -> "tasks:${row[0]}"
                }
                fun collect(key: String) {
                    val fields = row.filterIndexed { i, value ->
                        val column = table.columns[i].name
                        !(table.name == "tasks" && column == "stateRevision" ||
                            table.name == "calendar_years" && column in setOf("revision", "pendingSyncRevision") ||
                            table.name == "personal_day_overrides" && column in setOf("revision", "pendingSyncRevision", "createdAt", "updatedAt") ||
                            table.name == "task_exceptions" && column == "occurrenceMode" && value == null ||
                            table.name == "calendar_days" && column == "statutoryHoliday" && value == null ||
                            table.name == "calendar_datasets" && (column == "formatVersion" && value == 1L ||
                                column == "holidayPeriodsJson" && value == null))
                    }
                    val bytes = JSONArray(listOf(table.name, JSONArray(fields.map { it ?: JSONObject.NULL })))
                        .toString().toByteArray(Charsets.UTF_8)
                    grouped.getOrPut(key) { mutableListOf() }.add(digest.digest(bytes))
                }
                if (scope != null && (scope in scopes || table.name == "calendar_years" && yearFingerprintsNeeded)) collect(scope)
                if (table.name == "reminder_deliveries") {
                    val delivery = "reminder_deliveries:${row[0]}:${row[1]}"
                    if (delivery in scopes) collect(delivery)
                }
            }
            val fingerprints = grouped.mapValues { (_, hashes) ->
                hashes.sortWith { a, b ->
                    var order = 0
                    for (i in a.indices) {
                        order = a[i].compareTo(b[i])
                        if (order != 0) break
                    }
                    order
                }
                for (hash in hashes) digest.update(hash)
                digest.digest().joinToString("") { "%02x".format(it) }
            }
            return SourceContent(fingerprints, datasetYears)
        }

        private fun appendNewConflicts() {
            if (proposed.isEmpty()) return
            val known = records.values.map { record ->
                Pending(record.getString("scope"), record.getString("reason"),
                    record.getJSONObject("current"), record.getJSONObject("incoming"))
            }
            val requested = mutableMapOf<String, MutableSet<String>>()
            for (item in known + proposed) {
                val scope = if (item.scope.startsWith("calendar_days:"))
                    "calendar_datasets:${item.scope.substringAfter(':')}" else item.scope
                for (side in listOf(item.current, item.incoming))
                    requested.getOrPut(side.getString("data")) { mutableSetOf() }.add(scope)
            }
            val sourceCache = mutableMapOf<String, SourceContent>()
            fun content(side: JSONObject): SourceContent {
                val data = side.getString("data")
                // The bundle validator already checks that each manifest binds the raw data.
                return sourceCache.getOrPut(data) { sourceContent(side, requested.getValue(data)) }
            }
            fun key(item: Pending): LogicalConflict {
                val left = content(item.current)
                val right = content(item.incoming)
                val scope = item.scope
                val supported = listOf("tasks:", "categories:", "calendar_datasets:", "calendar_days:",
                    "calendar_years:", "reminder_deliveries:", "personal_day_overrides:", "history_adjustment_events:")
                    .any { scope.startsWith(it) }
                val key = when {
                    scope.startsWith("calendar_years:") ->
                        right.datasetYears[scope.substringAfter(':')]?.let { "year:$it" }
                    scope.startsWith("calendar_days:") -> "calendar_datasets:${scope.substringAfter(':')}"
                    supported -> scope
                    else -> null
                }
                // Unknown legacy scopes keep exact raw identity and are never collapsed by an empty projection.
                val current = if (key == null) item.current.getString("data") else left.rowsByScope[key]
                val incoming = if (key == null) item.incoming.getString("data") else right.rowsByScope[key]
                return LogicalConflict(scope, item.reason, item.incoming.getString("data"), current, incoming)
            }
            val seen = known.mapTo(mutableSetOf()) { key(it) }
            for (item in proposed) {
                if (!seen.add(key(item))) continue
                val identity = JSONArray(listOf(item.scope, item.reason, item.current, item.incoming))
                    .toString().byteInputStream().use(BackupFormat::digest)
                val record = JSONObject().put("id", identity).put("scope", item.scope).put("reason", item.reason)
                    .put("createdAt", now.toString()).put("state", "UNRESOLVED")
                    .put("policy", "CURRENT_ACTIVE_INCOMING_ISOLATED")
                    .put("current", item.current).put("incoming", item.incoming)
                requireBackup(records.putIfAbsent(identity, record) == null, "冲突档案身份不一致")
            }
        }

        fun finish(target: File): File? {
            appendNewConflicts()
            if (records.isEmpty()) return null
            requireBackup(records.size<=10000)
            val used=records.values.flatMap {r-> listOf("current","incoming").flatMap {side->val s=r.getJSONObject(side);listOf(s.getString("data"),s.getString("manifest"))}}.toSet()
            ZipOutputStream(target.outputStream().buffered()).use {zip ->
                fun entry(name:String,body:(java.io.OutputStream)->Unit) {zip.putNextEntry(ZipEntry(name).apply{time=0});body(zip);zip.closeEntry()}
                entry("index.json"){it.write(JSONObject().put("format",1).put("records",JSONArray(records.values.toList())).toString().toByteArray(Charsets.UTF_8))}
                used.sorted().forEach {name->entry(name){out->blobs.getValue(name).inputStream().use{it.copyTo(out)}}}
            }
            FileOutputStream(target,true).use{it.fd.sync()};validate(target);return target
        }
    }
}
