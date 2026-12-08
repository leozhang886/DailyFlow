package com.dailyflow.app.backup

import android.content.Context
import java.io.File
import org.json.JSONObject

/** Raw preflight groups are retired only when an equivalent verified image remains. */
internal object SealRetention {
    private val directoryName = Regex("preflight-[0-9a-f]{32}")
    private val hash = Regex("[0-9a-f]{64}")
    private const val CLOSED = "normal-close.json"
    private data class Seal(val directory: File, val createdAt: Long, val imageHash: String, val members: List<File>)

    fun closed(directory: File) {
        val status = File(directory, "status.json")
        val record = JSONObject().put("state", "COMMITTED").put("statusSha256", BackupFormat.sha(status))
        DatabaseFileLifecycle.write(File(directory, CLOSED), record)
    }

    private fun load(folder: File, source: String, closed: Boolean): Seal? = try {
        readSeal(folder, source, closed)
    } catch (_: Exception) { null }

    private fun readSeal(folder: File, source: String, closed: Boolean): Seal {
        requireBackup(folder.isDirectory && folder.name.matches(directoryName) &&
            folder.canonicalFile == File(folder.parentFile!!.canonicalFile, folder.name))
        val status = File(folder, "status.json")
        val metadata = DatabaseFileLifecycle.read(status)
        requireBackup(metadata.getInt("format") == 1 && metadata.getString("state") == "VALIDATED_FOR_OPEN" &&
            metadata.getString("source") == source && metadata.getString("operationId") == folder.name.removePrefix("preflight-") &&
            metadata.getInt("schema") == 5 && !metadata.getBoolean("hasUnsafeAlarm"))
        val image = metadata.getString("imageSha256")
        requireBackup(image.matches(hash) && metadata.getJSONObject("recordCounts").getLong("tasks") >= 0)
        val members = mutableListOf(status, File(folder, "seal-manifest.json"), File(folder, "seal.sha256"))
        if (closed) {
            val marker = File(folder, CLOSED)
            val record = DatabaseFileLifecycle.read(marker)
            requireBackup(record.getString("state") == "COMMITTED" && record.getString("statusSha256") == BackupFormat.sha(status))
            members.add(marker)
        }
        val manifest = members[1]
        requireBackup(DatabaseFileLifecycle.regular(members[2]) && members[2].length() == 64L)
        val manifestHash = BackupFormat.sha(manifest)
        requireBackup(members[2].readText(Charsets.US_ASCII) == manifestHash && metadata.getString("manifestSha256") == manifestHash)
        val manifestData = DatabaseFileLifecycle.read(manifest)
        requireBackup(manifestData.getInt("format") == 1)
        val entries = manifestData.getJSONArray("files")
        val allowed = DatabaseFileLifecycle.suffixes.map { source + it }.toSet()
        val seen = mutableSetOf<String>()
        for (i in 0 until entries.length()) {
            val entry = entries.getJSONObject(i)
            val name = entry.getString("name")
            requireBackup(name in allowed && seen.add(name))
            val part = File(folder, name)
            requireBackup(DatabaseFileLifecycle.regular(part) && part.length() == entry.getLong("sealedBytes") &&
                part.length() == entry.getLong("originalBytes"))
            val digest = BackupFormat.sha(part)
            requireBackup(digest == entry.getString("sealedSha256") && digest == entry.getString("originalSha256"))
            members.add(part)
        }
        requireBackup(source in seen && folder.list()?.toSet() == members.map { it.name }.toSet())
        return Seal(folder, metadata.getLong("createdAt"), image, members)
    }

    fun prune(context: Context, source: String, newest: File) {
        val latest = load(newest, source, closed = false) ?: return
        val older = newest.parentFile!!.listFiles().orEmpty().filter { it != newest }
            .mapNotNull { load(it, source, closed = true) }
            .sortedWith(compareByDescending<Seal> { it.createdAt }.thenByDescending { it.directory.name })
        val retained = listOf(latest) + older.take(4)
        if (retained.size < 5) return
        val coverage = retained.associateBy { it.imageHash }.toMutableMap()
        for (old in older.drop(4)) {
            val replacement = coverage[old.imageHash]
            if (replacement == null) {
                coverage[old.imageHash] = old
                continue
            }
            val target = File(old.directory.parentFile, "retired-" + old.directory.name)
            requireBackup(!DatabaseFileLifecycle.present(target))
            val record = JSONObject().put("type", "PREFLIGHT").put("source", source)
                .put("operationId", old.directory.name.removePrefix("preflight-"))
                .put("retained", replacement.directory.name)
                .put("imageSha256", old.imageHash).put("files", DatabaseFileLifecycle.inventory(old.members))
            DatabaseFileLifecycle.record(context, "cleanup", old.directory.name, record.put("state", "CLEANUP_PENDING"))
            // Retire the complete group in a single rename. Interrupted removals remain retired evidence.
            if (!old.directory.renameTo(target)) continue
            for (part in old.members) requireBackup(File(target, part.name).delete())
            requireBackup(target.delete())
            DatabaseFileLifecycle.record(context, "cleanup", old.directory.name, record.put("state", "DELETED"))
        }
    }
}
