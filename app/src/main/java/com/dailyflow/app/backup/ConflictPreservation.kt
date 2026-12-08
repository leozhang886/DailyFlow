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

    fun install(context: Context, name: String, bundle: File?): String? {
        requireBackup(ActiveDatabase.validName(name))
        if (bundle == null) return null
        validate(bundle)
        val target = store(context, name); target.parentFile!!.mkdirs()
        if (target.exists()) requireBackup(BackupFormat.sha(target) == BackupFormat.sha(bundle), "已有冲突仓与新库不一致")
        else bundle.inputStream().use { BackupFormat.copyBounded(it, target, MAX_BUNDLE) }
        requireBackup(BackupFormat.sha(target) == BackupFormat.sha(bundle))
        return BackupFormat.sha(target)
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
        fun conflict(scope: String, reason: String, current: JSONObject, incoming: JSONObject) {
            val identity="$scope\n$reason\n$current\n$incoming".byteInputStream().use(BackupFormat::digest)
            records.putIfAbsent(identity,JSONObject().put("id",identity).put("scope",scope).put("reason",reason)
                .put("createdAt",now.toString()).put("state","UNRESOLVED").put("policy","CURRENT_ACTIVE_INCOMING_ISOLATED")
                .put("current",current).put("incoming",incoming))
        }
        fun finish(target: File): File? {
            if(records.isEmpty())return null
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
