package com.dailyflow.app.data

import com.dailyflow.app.backup.BackupFailure
import com.dailyflow.app.backup.BackupSchema

/** Exact version and identity allowlist, aligned with the exported Room schemas. */
object SchemaContracts {
    const val currentVersion = 8
    private const val identityV7 = "132a7ae8bd547693efefa85462609f25"
    const val currentIdentity = "132a7ae8bd547693efefa85462609f25"
    private val previous = listOf("d7c3aa9526c623c0b0552c83c35cdcf6", "9138a9aee00e3cb5091915e95f165d23", "d53f3fc74a1b32bdb4d0cacf0c299ab1", "3709c54bd97ba71b740ecc631cce7ff9", "dfd0c6c3a1d63f61c9f1a6986793b0e1", "bfada4716d314489956f7f74290c7f5d")
    fun identity(version:Int):String=when(version){in 1..6->previous[version-1];7->identityV7;currentVersion->currentIdentity;else->throw BackupFailure("数据库版本不支持")}
    fun tables(version:Int):Set<String> {
        if(version !in 1..currentVersion)throw BackupFailure("数据库版本不支持")
        if(version >= 6)return BackupSchema.tablesFor(version).map{it.name}.toSet()
        return BackupSchema.v5Tables.filter{when(it.name){"recurrence_versions"->version>=4;"reminder_rules","reminder_overrides","reminder_deliveries","reminder_alarm"->version>=5;else->true}}.map{it.name}.toSet()
    }
}
