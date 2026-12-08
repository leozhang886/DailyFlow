package com.dailyflow.app.backup

import android.content.Context
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Raw preflight groups are retired only when an equivalent verified image remains. */
internal object SealRetention {
    private val directoryName = Regex("preflight-[0-9a-f]{32}")
    private val hash = Regex("[0-9a-f]{64}")
    private const val CLOSED = "normal-close.json"
    private data class Seal(val directory: File, val createdAt: Long, val imageHash: String,
        val members: List<File>, val raw: Map<String, Part>) {
        val proof get() = imageHash to raw
    }
    private data class Part(val bytes: Long, val sha256: String)

    enum class InventoryKind { NORMAL, DISTINCT, FORMER_SOURCE }

    fun classify(directories: List<File>, currentSource: String?): Map<File, InventoryKind> = buildMap {
        val verified = directories.mapNotNull { directory ->
            try {
                val source = DatabaseFileLifecycle.read(File(directory, "status.json")).getString("source")
                if (ActiveDatabase.validName(source)) load(directory, source)?.let { source to it } else null
            } catch (_: Exception) { null }
        }
        val current = mutableListOf<Seal>()
        for ((source, seal) in verified) {
            if (source == currentSource) current.add(seal)
            else put(seal.directory, InventoryKind.FORMER_SOURCE)
        }
        val sorted = current.sortedWith(compareByDescending<Seal> { it.createdAt }.thenByDescending { it.directory.name })
        val coverage = mutableSetOf<Pair<String, Map<String, Part>>>()
        for ((index, seal) in sorted.withIndex()) {
            val firstOfKind = coverage.add(seal.proof)
            put(seal.directory, if (index >= 5 && firstOfKind) InventoryKind.DISTINCT else InventoryKind.NORMAL)
        }
    }

    fun opened(directory: File) = attest(directory, "OPENED")
    fun closed(directory: File) = attest(directory, "COMMITTED")

    private fun attest(directory: File, state: String) {
        val status = File(directory, "status.json")
        val record = JSONObject().put("state", state).put("statusSha256", BackupFormat.sha(status))
        DatabaseFileLifecycle.write(File(directory, CLOSED), record)
    }

    private fun load(folder: File, source: String): Seal? = try {
        readSeal(folder, source)
    } catch (_: Exception) { null }

    private fun readSeal(folder: File, source: String): Seal {
        requireBackup(folder.isDirectory && folder.name.matches(directoryName) &&
            folder.canonicalFile == File(folder.parentFile!!.canonicalFile, folder.name))
        val status = File(folder, "status.json")
        val metadata = DatabaseFileLifecycle.read(status)
        requireBackup(metadata.getInt("format") == 1 && metadata.getString("state") == "VALIDATED_FOR_OPEN" &&
            metadata.getString("source") == source && metadata.getString("operationId") == folder.name.removePrefix("preflight-") &&
            metadata.getInt("schema") in setOf(5,6) && !metadata.getBoolean("hasUnsafeAlarm"))
        val image = metadata.getString("imageSha256")
        requireBackup(image.matches(hash) && metadata.getJSONObject("recordCounts").getLong("tasks") >= 0)
        val members = mutableListOf(status, File(folder, "seal-manifest.json"), File(folder, "seal.sha256"))
        val marker = File(folder, CLOSED)
        val record = DatabaseFileLifecycle.read(marker)
        requireBackup(record.getString("state") in setOf("OPENED", "COMMITTED") &&
            record.getString("statusSha256") == BackupFormat.sha(status))
        members.add(marker)
        val manifest = members[1]
        requireBackup(DatabaseFileLifecycle.regular(members[2]) && members[2].length() == 64L)
        val manifestHash = BackupFormat.sha(manifest)
        requireBackup(members[2].readText(Charsets.US_ASCII) == manifestHash && metadata.getString("manifestSha256") == manifestHash)
        val manifestData = DatabaseFileLifecycle.read(manifest)
        requireBackup(manifestData.getInt("format") == 1)
        val entries = manifestData.getJSONArray("files")
        val allowed = DatabaseFileLifecycle.suffixes.map { source + it }.toSet()
        val raw = mutableMapOf<String, Part>()
        for (i in 0 until entries.length()) {
            val entry = entries.getJSONObject(i)
            val name = entry.getString("name")
            requireBackup(name in allowed && name !in raw)
            val part = File(folder, name)
            requireBackup(DatabaseFileLifecycle.regular(part) && part.length() == entry.getLong("sealedBytes") &&
                part.length() == entry.getLong("originalBytes"))
            val digest = BackupFormat.sha(part)
            requireBackup(digest == entry.getString("sealedSha256") && digest == entry.getString("originalSha256"))
            raw[name] = Part(part.length(), digest)
            members.add(part)
        }
        requireBackup(source in raw && folder.list()?.toSet() == members.map { it.name }.toSet())
        return Seal(folder, metadata.getLong("createdAt"), image, members, raw)
    }

    fun prune(context: Context, source: String, newest: File, fault: (String) -> Unit = {}) {
        val latest = load(newest, source) ?: return
        val root = newest.parentFile!!
        val older = root.listFiles().orEmpty().filter { it != newest }
            .mapNotNull { load(it, source) }
            .sortedWith(compareByDescending<Seal> { it.createdAt }.thenByDescending { it.directory.name })
        val retained = listOf(latest) + older.take(4)
        val coverage = retained.associateBy { it.proof }.toMutableMap()
        val redundant = mutableListOf<Pair<Seal, Seal>>()
        for (old in older.drop(4)) {
            val replacement = coverage[old.proof]
            if (replacement == null) coverage[old.proof] = old
            else redundant.add(old to replacement)
        }
        // Only a currently verified surviving group can authorize resuming an interrupted retirement.
        resume(context, root, source, coverage, fault)
        if (retained.size < 5) return
        for ((old, replacement) in redundant) {
            val target = File(root, "retired-" + old.directory.name)
            if (!DatabaseFileLifecycle.absent(target)) continue
            val existing = File(DatabaseFileLifecycle.root(context), "cleanup/${old.directory.name}.json")
            if (!DatabaseFileLifecycle.absent(existing)) {
                val intent = try { DatabaseFileLifecycle.read(existing) } catch (_: Exception) { continue }
                if (intent.optString("state") != "CLEANUP_PENDING" ||
                    intent.optString("source") != source || intent.optString("type") != "PREFLIGHT") continue
            }
            val record = JSONObject().put("type", "PREFLIGHT").put("source", source)
                .put("operationId", old.directory.name.removePrefix("preflight-"))
                .put("retained", replacement.directory.name)
                .put("imageSha256", old.imageHash).put("files", DatabaseFileLifecycle.inventory(old.members))
                .put("state", "CLEANUP_PENDING")
            DatabaseFileLifecycle.record(context, "cleanup", old.directory.name, record)
            if (!old.directory.renameTo(target)) continue
            fault("seal-after-retire")
            complete(context, target, old.directory.name, record, receiptParts(record.getJSONArray("files"), source), fault)
        }
    }

    private fun receiptParts(entries: JSONArray, source: String): Map<String, Part> {
        val rawNames = DatabaseFileLifecycle.suffixes.map { source + it }.toSet()
        val metadata = setOf("status.json", "seal-manifest.json", "seal.sha256", CLOSED)
        val parts = linkedMapOf<String, Part>()
        for (index in 0 until entries.length()) {
            val entry = entries.getJSONObject(index)
            val name = entry.getString("name")
            val part = Part(entry.getLong("bytes"), entry.getString("sha256"))
            requireBackup((name in rawNames || name in metadata) && part.bytes >= 0 && part.sha256.matches(hash))
            requireBackup(parts.put(name, part) == null)
        }
        requireBackup(parts.keys.containsAll(metadata + source))
        return parts
    }

    private fun resume(context: Context, root: File, source: String,
        coverage: Map<Pair<String, Map<String, Part>>, Seal>, fault: (String) -> Unit) {
        val ledger = File(DatabaseFileLifecycle.root(context), "cleanup")
        for (file in ledger.listFiles().orEmpty()) {
            val name = file.name.removeSuffix(".json")
            if (!file.name.endsWith(".json") || !name.matches(directoryName)) continue
            try {
                val record = DatabaseFileLifecycle.read(file)
                if (record.optString("type") != "PREFLIGHT" || record.optString("source") != source ||
                    record.optString("operationId") != name.removePrefix("preflight-")) continue
                val original = File(root, name)
                val retired = File(root, "retired-$name")
                val state = record.optString("state")
                if (state == "DELETED") {
                    if (DatabaseFileLifecycle.absent(original) && DatabaseFileLifecycle.absent(retired)) continue
                    DatabaseFileLifecycle.record(context, "cleanup", name, record.put("state", "QUARANTINED")
                        .put("reason", "DELETED_SEAL_REAPPEARED"))
                } else if (state !in setOf("CLEANUP_PENDING", "CLEANUP_FAILED", "QUARANTINED")) continue
                if (!DatabaseFileLifecycle.absent(original)) continue
                // A terminal mismatch without surviving files cannot itself authorize a new receipt.
                if (record.optString("state") != "CLEANUP_PENDING" && DatabaseFileLifecycle.absent(retired)) continue
                val parts = receiptParts(record.getJSONArray("files"), source)
                val raw = parts.filterKeys { it in DatabaseFileLifecycle.suffixes.map { suffix -> source + suffix } }
                val replacement = coverage[record.getString("imageSha256") to raw] ?: continue
                record.put("retained", replacement.directory.name).put("resumed", true)
                complete(context, retired, name, record, parts, fault)
            } catch (_: Exception) { /* An unconfirmed group stays protected and visible. */ }
        }
    }

    fun retirementAbsent(root: File, name: String) = directoryName.matches(name) &&
        DatabaseFileLifecycle.absent(File(root, name)) && DatabaseFileLifecycle.absent(File(root, "retired-$name"))

    private fun complete(context: Context, target: File, name: String, record: JSONObject,
        expected: Map<String, Part>, fault: (String) -> Unit) {
        if (DatabaseFileLifecycle.present(target)) {
            requireBackup(target.isDirectory && target.canonicalFile == File(target.parentFile!!.canonicalFile, target.name))
            val remaining = target.listFiles() ?: throw BackupFailure("退役封存目录无法读取")
            // Validate the entire remaining subset before unlinking any member.
            requireBackup(remaining.all { file ->
                val proof = expected[file.name]
                proof != null && DatabaseFileLifecycle.regular(file) && file.length() == proof.bytes &&
                    BackupFormat.sha(file) == proof.sha256
            })
            DatabaseFileLifecycle.record(context, "cleanup", name, record.put("state", "CLEANUP_PENDING"))
            for (part in remaining.sortedBy { it.name }) {
                if (!part.delete()) {
                    DatabaseFileLifecycle.record(context, "cleanup", name, record.put("state", "CLEANUP_FAILED")
                        .put("reason", "UNLINK_FAILED"))
                    return
                }
                fault("seal-after-member")
            }
            if (!target.delete()) {
                DatabaseFileLifecycle.record(context, "cleanup", name, record.put("state", "CLEANUP_FAILED")
                    .put("reason", "UNLINK_FAILED"))
                return
            }
        }
        fault("seal-before-final-record")
        requireBackup(retirementAbsent(target.parentFile!!, name))
        record.remove("reason")
        DatabaseFileLifecycle.record(context, "cleanup", name,
            record.put("state", "DELETED").put("completedAt", System.currentTimeMillis()))
    }
}
