package com.dailyflow.app.backup

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import java.io.File

/** Android's default corruption callback may delete files. Recovery must preserve them. */
class PreservingOpenHelper(private val availableBytes: (() -> Long)? = null, private val fault: (String)->Unit = {}) : SupportSQLiteOpenHelper.Factory {
    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        val original = configuration.callback
        var firstAttempt: FirstDatabaseInitialization.Attempt? = null
        var callbackReportedFull = false
        fun observeCapacity(block: () -> Unit) {
            try { block() } catch (e: Exception) {
                if (firstAttempt != null && BackupDiskSpace.isFull(e)) callbackReportedFull = true
                throw e
            }
        }
        val callback = object : SupportSQLiteOpenHelper.Callback(original.version) {
            override fun onConfigure(db: SupportSQLiteDatabase) {
                callbackReportedFull = false
                observeCapacity { original.onConfigure(db) }
            }
            override fun onCreate(db: SupportSQLiteDatabase) = observeCapacity { original.onCreate(db) }
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = original.onUpgrade(db, oldVersion, newVersion)
            override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = original.onDowngrade(db, oldVersion, newVersion)
            override fun onOpen(db: SupportSQLiteDatabase) { original.onOpen(db);fault("inside-native-open") }
            override fun onCorruption(db: SupportSQLiteDatabase) {
                configuration.name?.takeIf(ActiveDatabase::validName)?.let{DatabaseOpenSafety.block(configuration.context,it,null,"RUNTIME_CORRUPTION")}
            }
        }
        val safe = SupportSQLiteOpenHelper.Configuration.builder(configuration.context).name(configuration.name).callback(callback)
            .noBackupDirectory(configuration.useNoBackupDirectory).allowDataLossOnRecovery(false).build()
        val delegate = FrameworkSQLiteOpenHelperFactory().create(safe)
        return object : SupportSQLiteOpenHelper by delegate {
            private val safetyIdentity=configuration.name?.let{DatabaseLease.key(configuration.context,it)}
            private var checked = false
            private var unconfirmedFirstAttempt = false
            private var lease: DatabaseLease? = null
            private var sealed: File? = null
            private var native: SupportSQLiteDatabase? = null
            @Synchronized private fun checkOriginal() {
                if (checked) return
                val name = configuration.name
                if (name != null) {
                    lease=DatabaseLease.acquire(configuration.context,name)
                    try {
                        if (ActiveDatabase.validName(name)) {
                            val context = configuration.context
                            val available = availableBytes ?: { DatabaseOpenSafety.free(context) }
                            firstAttempt = FirstDatabaseInitialization.prepare(context, name, lease!!, available)
                            if (firstAttempt == null) sealed = DatabaseOpenSafety.verify(context, name, lease!!, available, fault)
                        } else {
                            val original=configuration.context.getDatabasePath(name)
                            if(original.exists()) { val header=ByteArray(16);val size=original.inputStream().use{it.read(header)};requireBackup(size==16 && header.contentEquals("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)),"数据库文件损坏，未打开原件") }
                            else requireBackup(listOf("-wal","-shm","-journal").none{File(original.path+it).exists()},"主库缺失，未创建空库")
                        }
                    }catch(e:Exception){lease?.close();lease=null;throw e}
                }
                checked = true
            }
            @Synchronized private fun database(write:Boolean):SupportSQLiteDatabase {
                requireBackup(!unconfirmedFirstAttempt, DatabaseOpenSafety.MESSAGE)
                if(configuration.name?.let(ActiveDatabase::validName)==true)requireBackup(!ActiveDatabase.retired(configuration.context,configuration.name!!),"此连接属于恢复前原件，不能重新打开或写入")
                if(configuration.name?.let(ActiveDatabase::validName)==true && native?.inTransaction()!=true)requireBackup(!DamageRescue.blocksSource(configuration.context,configuration.name!!),"恢复计划已保存，请关闭并重新打开应用完成切换")
                if(checked && safetyIdentity!=null)requireBackup(!DatabaseOpenSafety.liveBlocked(safetyIdentity),DatabaseOpenSafety.MESSAGE)
                checkOriginal()
                val attempt = firstAttempt
                callbackReportedFull = false
                var nativeReturned = false
                val opened = try {
                    if (attempt != null) {
                        attempt.beforeOpen()
                        fault("first-init-before-native-open")
                    }
                    val db = if (write) delegate.writableDatabase else delegate.readableDatabase
                    nativeReturned = true
                    fault("after-native-open")
                    attempt?.verifyAndComplete(db, fault)
                    firstAttempt = null
                    db
                } catch(e:Exception){
                    if (attempt != null) {
                        val deferred = if (!nativeReturned && (callbackReportedFull || BackupDiskSpace.isFull(e))) {
                            runCatching { attempt.deferSpaceFailure(delegate::close, fault) }.getOrNull()
                        } else null
                        firstAttempt = null
                        if (deferred != null) {
                            lease?.close()
                            lease = null
                            checked = false
                            throw deferred
                        }
                        unconfirmedFirstAttempt = true
                        attempt.unconfirmed()
                        throw BackupFailure(DatabaseOpenSafety.MESSAGE)
                    }
                    val protectedName=configuration.name?.takeIf(ActiveDatabase::validName)
                    if(protectedName!=null) {
                        DatabaseOpenSafety.block(configuration.context,protectedName,sealed,"NATIVE_OPEN_FAILED")
                        // Keep the lease and damaged connection until process exit; close may erase WAL.
                    } else {
                        try{delegate.close();lease?.close();lease=null}catch(_:Exception){}
                        checked=false
                    }
                    throw e
                }
                val name = configuration.name
                if (native == null && name != null && ActiveDatabase.validName(name)) {
                    // The immutable seal operation completes once the actual native open succeeds.
                    // A later process exit can leave the live connection without a close callback.
                    try { sealed?.let(SealRetention::opened) } catch (_: Exception) { }
                    // A verified first open has no prior seal. With no managed stages,
                    // there is no work that needs the application-wide backup lease.
                    val needsMaintenance = attempt == null || runCatching {
                        StageFileLifecycle.groupNames(configuration.context).isNotEmpty()
                    }.getOrDefault(true)
                    if (needsMaintenance) DatabaseFileLifecycle.maintain(configuration.context, name, opened, sealed, fault)
                }
                native = opened
                return opened
            }
            override val writableDatabase: SupportSQLiteDatabase get() = database(true)
            override val readableDatabase: SupportSQLiteDatabase get() = database(false)
            @Synchronized override fun close() {
                // A known damaged or unconfirmed live connection must not checkpoint WAL on close.
                requireBackup(!unconfirmedFirstAttempt, DatabaseOpenSafety.MESSAGE)
                if(checked && safetyIdentity!=null)requireBackup(!DatabaseOpenSafety.liveBlocked(safetyIdentity),DatabaseOpenSafety.MESSAGE)
                val name = configuration.name
                val seal = sealed
                val normal = name != null && seal != null && native?.let {
                    DatabaseFileLifecycle.healthy(configuration.context, name, it)
                } == true
                try {
                    if (name != null && ActiveDatabase.validName(name) && native != null) fault("before-native-close")
                    delegate.close()
                } catch (e: Exception) {
                    if (name != null && ActiveDatabase.validName(name)) {
                        val deferred = if (native != null && BackupDiskSpace.isFull(e)) {
                            try {
                                DatabaseOpenSafety.deferAfterCloseSpace(configuration.context, name, checkNotNull(lease), sealed)
                            } catch (_: Exception) { false }
                        } else false
                        if (!deferred) DatabaseOpenSafety.block(configuration.context, name, sealed, "NATIVE_CLOSE_FAILED")
                    }
                    throw e
                }
                if (normal) try { SealRetention.closed(checkNotNull(seal)) } catch (_: Exception) { }
                lease?.close();lease=null;checked=false;native=null;sealed=null
            }
        }
    }
}
