package com.dailyflow.app.backup

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import org.json.JSONArray
import org.json.JSONObject

internal enum class StorageClass { NORMAL_SEALS, PROTECTED, ISOLATED, ACTIVE, RECORDS }
internal data class StorageGroup(val category: StorageClass, val bytes: Long, val reason: String)
internal data class StorageCleanup(val completedAt: Long, val bytes: Long, val resumed: Boolean)
internal data class StorageReport(
    val groups: List<StorageGroup>, val freeBytes: Long, val complete: Boolean,
    val lastCleanup: StorageCleanup?, val operationLocked: Boolean = false,
    val preflightRequiredBytes: Long = BackupDiskSpace.RESERVE
) {
    val lowSpace get() = freeBytes < preflightRequiredBytes

    fun diagnostics(): JSONObject = JSONObject().put("format", 1).put("freeBytes", freeBytes)
        .put("complete", complete).put("operationLocked", operationLocked).put("preflightRequiredBytes", preflightRequiredBytes)
        .put("groups", JSONArray(groups.groupBy { it.category to it.reason }.map { (key, rows) ->
            JSONObject().put("category", key.first.name).put("reason", key.second)
                .put("count", rows.size).put("bytes", rows.sumOf { it.bytes })
        })).apply {
            lastCleanup?.let {
                put("lastCleanup", JSONObject().put("completedAt", it.completedAt)
                    .put("bytes", it.bytes).put("resumed", it.resumed))
            }
        }
}

/** Reports actual files under the owned roots. The inventory does not open any SQLite database. */
internal object StorageInventory {
    fun read(context: Context, freeBytes: Long): StorageReport {
        val lease = try { DatabaseFileLifecycle.acquire(context) } catch (_: Exception) {
            return StorageReport(emptyList(), freeBytes, complete = false, lastCleanup = null, operationLocked = true)
        }
        return lease.use { Scanner(context).report(freeBytes) }
    }

    private class Scanner(private val context: Context) {
        private val groups = mutableListOf<StorageGroup>()
        private val lifecycle = DatabaseFileLifecycle.root(context)
        private var complete = true

        private fun children(directory: File): List<File> {
            if (!DatabaseFileLifecycle.present(directory)) return emptyList()
            if (!Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                directory.canonicalFile != File(directory.parentFile!!.canonicalFile, directory.name)) {
                complete = false
                return emptyList()
            }
            return directory.listFiles()?.sortedBy { it.name } ?: run { complete = false; emptyList() }
        }

        private fun bytes(file: File, depth: Int = 0): Long = try {
            val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            when {
                attrs.isRegularFile && DatabaseFileLifecycle.regular(file) -> attrs.size()
                attrs.isDirectory && depth < 16 -> children(file).sumOf { bytes(it, depth + 1) }
                else -> { complete = false; 0 }
            }
        } catch (_: Exception) { complete = false; 0 }

        private fun add(category: StorageClass, reason: String, files: List<File>) {
            if (files.isNotEmpty()) groups.add(StorageGroup(category, files.sumOf { bytes(it) }, reason))
        }

        private fun describeSeal(file: File, verified: SealRetention.InventoryKind?) {
            if (Files.isSymbolicLink(file.toPath())) {
                add(StorageClass.ISOLATED, "UNVERIFIED_LINK", listOf(file))
                return
            }
            val (category, reason) = when {
                file.name.startsWith("retired-preflight-") -> StorageClass.ISOLATED to "RETIREMENT_RECHECK"
                verified == SealRetention.InventoryKind.NORMAL -> StorageClass.NORMAL_SEALS to "VERIFIED_PREFLIGHT"
                verified == SealRetention.InventoryKind.DISTINCT -> StorageClass.PROTECTED to "DISTINCT_VERIFIED_HISTORY"
                verified == SealRetention.InventoryKind.FORMER_SOURCE -> StorageClass.PROTECTED to "VERIFIED_FORMER_SOURCE"
                file.name.startsWith("preflight-") && (DatabaseFileLifecycle.present(File(file, "keep")) ||
                    sealState(file) == "FAILED_EVIDENCE_RETAINED" || blockedOpenSeal(file)) -> StorageClass.PROTECTED to "PINNED_OR_FAILED_SEAL"
                file.name.startsWith("preflight-") -> StorageClass.ISOLATED to "UNVERIFIED_SEAL"
                file.name.startsWith("sealed-") || file.name.startsWith("work-") ||
                    file.name.startsWith("incoming-") || file.name.contains("request") ||
                    file.name.startsWith("completed-") -> StorageClass.PROTECTED to "RESCUE_MATERIAL"
                else -> StorageClass.ISOLATED to "UNKNOWN_RESCUE_FILE"
            }
            add(category, reason, listOf(file))
        }

        private fun blockedOpenSeal(file: File): Boolean = try {
            val status = DatabaseFileLifecycle.read(File(file, "status.json"))
            val proof = DatabaseFileLifecycle.read(File(file, "normal-close.json"))
            val source = status.getString("source")
            ActiveDatabase.validName(source) && proof.optString("state") == "OPENED" &&
                DatabaseOpenSafety.blocked(context, source)
        } catch (_: Exception) { false }

        private fun sealState(file: File): String = try {
            DatabaseFileLifecycle.read(File(file, "status.json")).optString("state")
        } catch (_: Exception) { "" }

        private fun stage(name: String, directory: File?, files: List<File>) {
            val record = directory?.takeIf { Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) }?.let {
                try { DatabaseFileLifecycle.read(File(it, "state.json")) } catch (_: Exception) { null }
            }
            val owned = record != null && record.optInt("format") == 1 && record.optString("type") == "STAGING" &&
                record.optString("database") == name && record.optString("operationId") == directory?.name
            val phase = record?.optString("state")?.let { value -> StagePhase.entries.firstOrNull { it.name == value } }
            val leased = owned && files.isNotEmpty() && try {
                DatabaseLease.acquire(context, name).use { false }
            } catch (_: Exception) { true }
            val (category, reason) = when {
                leased -> StorageClass.ACTIVE to "STAGE_LEASE_UNAVAILABLE"
                !owned || phase == null -> StorageClass.ISOLATED to "UNKNOWN_STAGE"
                files.isEmpty() -> StorageClass.PROTECTED to "RETAINED_STAGE_INPUT"
                files.size > 1 || files.singleOrNull()?.name != name -> StorageClass.ISOLATED to "STAGE_COMPANIONS"
                phase == StagePhase.COMMITTING -> StorageClass.PROTECTED to "COMMIT_UNCONFIRMED"
                phase in setOf(StagePhase.CREATED, StagePhase.WRITING, StagePhase.VALIDATING) ->
                    StorageClass.ISOLATED to phase.name
                else -> StorageClass.PROTECTED to "STAGE_REQUIRES_PROOF"
            }
            add(category, reason, files + listOfNotNull(directory?.takeIf(DatabaseFileLifecycle::present)))
        }

        private fun selected(): String? {
            val pointer = File(context.filesDir, "active-data.json")
            if (listOf("", ".bak", ".new").none { DatabaseFileLifecycle.present(File(pointer.path + it)) }) return "dailyflow.db"
            return try {
                val record = DatabaseFileLifecycle.read(pointer)
                record.getString("name").takeIf { record.getInt("format") in setOf(1,2) && ActiveDatabase.validName(it) &&
                    DatabaseFileLifecycle.regular(context.getDatabasePath(it)) }
            } catch (_: Exception) { null }
        }

        fun report(freeBytes: Long): StorageReport {
            val selected = selected()
            val rescue = children(File(context.filesDir, "data-rescue"))
            val candidates = rescue.filter { it.name.startsWith("preflight-") &&
                Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) && !blockedOpenSeal(it) }
            val verified = SealRetention.classify(candidates, selected)
            rescue.forEach { describeSeal(it, verified[it]) }
            children(File(context.filesDir, "data-backups")).forEach {
                add(StorageClass.PROTECTED, "USER_OR_PRE_RESTORE_BACKUP", listOf(it))
            }
            for(directory in listOf("backup-conflicts","backup-merge","backup-merge-retired"))children(File(context.filesDir,directory)).forEach {
                add(StorageClass.PROTECTED,"MERGE_AND_CONFLICT_EVIDENCE",listOf(it))
            }
            val stageNames = StageFileLifecycle.groupNames(context)
            for (name in stageNames.sorted()) {
                stage(name, StageFileLifecycle.directory(context, name), DatabaseFileLifecycle.group(context.getDatabasePath(name)))
            }
            val directories = stageNames.mapNotNull { StageFileLifecycle.directory(context, it)?.name }.toSet()
            children(File(lifecycle, "stages")).filter { it.name !in directories }.forEach {
                add(StorageClass.ISOLATED, "UNKNOWN_OPERATION_DIRECTORY", listOf(it))
            }
            val names = context.databaseList().map { path ->
                DatabaseFileLifecycle.suffixes.drop(1).fold(path) { name, suffix -> name.removeSuffix(suffix) }
            }.toSet()
            for (name in names.sorted()) {
                val files = DatabaseFileLifecycle.group(context.getDatabasePath(name))
                when {
                    ActiveDatabase.validName(name) && name != selected -> add(StorageClass.PROTECTED, "FORMER_OR_UNCONFIRMED_LIVE_DATABASE", files)
                    name.startsWith("dfbackup-stage-") && name !in stageNames -> add(StorageClass.ISOLATED, "LEGACY_STAGE_NAME", files)
                    name.startsWith("dfbackup-merge-") || name.startsWith("dfbackup-source-check-") || name.startsWith("dfcheck-") -> add(StorageClass.PROTECTED,"MERGE_WORKING_DATABASE",files)
                }
            }
            children(File(context.cacheDir, "backup-work")).forEach {
                add(StorageClass.PROTECTED, "BACKUP_WORK_OR_PREVIEW", listOf(it))
            }
            val proofGroups = children(context.cacheDir).filter {
                it.name.startsWith("dfguard-") || it.name.startsWith("dfstage-proof-")
            }.groupBy { file ->
                DatabaseFileLifecycle.suffixes.drop(1).fold(file.name) { name, suffix -> name.removeSuffix(suffix) }
            }
            proofGroups.values.forEach { add(StorageClass.ISOLATED, "INTERRUPTED_PROOF_COPY", it) }
            children(lifecycle).filter { it.name != "stages" }.forEach {
                add(StorageClass.RECORDS, "LIFECYCLE_LEDGER", listOf(it))
            }
            add(StorageClass.RECORDS, "DATABASE_SAFETY_RECORDS", children(File(context.filesDir, "database-safety")))
            val last = children(File(lifecycle, "cleanup")).mapNotNull(::cleanup).maxByOrNull { it.completedAt }
            val required = selected?.let {
                BackupDiskSpace.preflightRequired(DatabaseFileLifecycle.group(context.getDatabasePath(it)))
            } ?: BackupDiskSpace.RESERVE
            return StorageReport(groups.toList(), freeBytes, complete, last, preflightRequiredBytes = required)
        }

        private fun cleanup(file: File): StorageCleanup? = try {
            val receipt = DatabaseFileLifecycle.read(file)
            val name = file.name.removeSuffix(".json")
            val removed = when (receipt.optString("type")) {
                "STAGING" -> StageFileLifecycle.directory(context, name) != null &&
                    receipt.optString("database") == name && DatabaseFileLifecycle.groupAbsent(context.getDatabasePath(name))
                "PREFLIGHT" -> SealRetention.retirementAbsent(File(context.filesDir, "data-rescue"), name)
                else -> false
            }
            if (receipt.optString("state") != "DELETED" || !removed) null
            else {
                val items = receipt.getJSONArray("files")
                val total = (0 until items.length()).sumOf { items.getJSONObject(it).getLong("bytes") }
                StorageCleanup(receipt.optLong("completedAt", file.lastModified()), total, receipt.optBoolean("resumed"))
            }
        } catch (_: Exception) { null }
    }
}
