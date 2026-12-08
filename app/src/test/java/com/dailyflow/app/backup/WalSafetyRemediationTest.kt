package com.dailyflow.app.backup

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.*
import java.io.File
import java.io.RandomAccessFile
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],application=Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class WalSafetyRemediationTest {
    private val ctx get()=ApplicationProvider.getApplicationContext<Context>()
    private val original get()=ctx.getDatabasePath("dailyflow.db")
    private fun side(suffix:String)=File(original.path+suffix)
    private fun files()=listOf("","-wal","-shm","-journal").map(::side).filter{it.isFile}
    private fun hashes()=files().associate{it.name to BackupFormat.sha(it)}
    private fun seals()=File(ctx.filesDir,"data-rescue").listFiles().orEmpty().filter{it.name.startsWith("preflight-")}
    private fun builder(free:(()->Long)?=null,fault:(String)->Unit={}):DailyFlowDatabase = Room.databaseBuilder(ctx,DailyFlowDatabase::class.java,"dailyflow.db").openHelperFactory(PreservingOpenHelper(free,fault)).addMigrations(MIGRATION_1_2,MIGRATION_2_3,MIGRATION_3_4,MIGRATION_4_5).build()
    private suspend fun fixture() {
        val initial=DailyFlowDatabase.open(ctx,"wal-fixture.db")
        initial.taskDao().insertTask(TaskEntity("base","base","",LocalDate.of(2030,1,1),createdAt=1,updatedAt=1));initial.close()
        val source=ctx.getDatabasePath("wal-fixture.db")
        val writer=SQLiteDatabase.openDatabase(source.path,null,SQLiteDatabase.OPEN_READWRITE)
        writer.enableWriteAheadLogging();writer.rawQuery("PRAGMA wal_autocheckpoint=0",null).use{while(it.moveToNext()){}}
        writer.execSQL("INSERT INTO tasks(id,title,note,startDate,sortOrder,createdAt,updatedAt,priority,stateRevision) VALUES('wal','second committed row','private fixture',0,0,1,1,0,0)")
        for(suffix in listOf("","-wal","-shm")){val file=File(source.path+suffix);if(file.isFile)file.copyTo(side(suffix))}
        writer.close();assertTrue(side("-wal").length()>32)
    }
    private fun flip(file:File,offset:Long){RandomAccessFile(file,"rw").use{it.seek(offset);val b=it.readByte();it.seek(offset);it.writeByte(b.toInt() xor 1)}}
    private suspend fun blocked(free:(()->Long)?=null,fault:(String)->Unit={}) {
        val before=hashes();val db=builder(free,fault)
        try{try{db.taskDao().taskCount();fail("Uncertain input must not open original SQLite") }catch(e:BackupFailure){assertTrue(e.explanation.contains("原件"))}}finally{db.close()}
        assertEquals(before,hashes());assertTrue(DatabaseOpenSafety.blocked(ctx,"dailyflow.db"));assertTrue(seals().isNotEmpty())
    }
    private fun sealedEquals(before:Map<String,String>) {val seal=seals().last();for((name,hash)in before)assertEquals(hash,BackupFormat.sha(File(seal,name)))}
    @Test fun healthyUncheckpointedWalRetainsBothCommittedTasks()=runBlocking {fixture();val before=hashes();val db=builder();try{assertEquals(2,db.taskDao().taskCount());assertNotNull(db.taskDao().task("wal"))}finally{db.close()};sealedEquals(before);assertFalse(DatabaseOpenSafety.blocked(ctx,"dailyflow.db"));assertEquals("VALIDATED_FOR_OPEN",JSONObject(File(seals().last(),"status.json").readText()).getString("state"))}
    @Test fun healthyWalWithoutShmCanRebuildOnlyAfterValidation()=runBlocking {fixture();side("-shm").delete();val before=hashes();val db=builder();try{assertEquals(2,db.taskDao().taskCount())}finally{db.close()};sealedEquals(before)}
    @Test fun headerChecksumFailurePreservesOriginalAndVerifiedSeal()=runBlocking {fixture();flip(side("-wal"),24);val before=hashes();blocked();sealedEquals(before)}
    @Test fun frameChecksumFailureIsNotSilentlyIgnored()=runBlocking {fixture();flip(side("-wal"),48);val before=hashes();blocked();sealedEquals(before)}
    @Test fun tornLastPageIsNotSilentlyTruncated()=runBlocking {fixture();RandomAccessFile(side("-wal"),"rw").use{it.setLength(it.length()-1)};val before=hashes();blocked();sealedEquals(before)}
    @Test fun unknownWalVersionBlocksBeforeNativeOpen()=runBlocking {fixture();flip(side("-wal"),4);blocked()}
    @Test fun mismatchedFrameSaltIsNotAcceptedAsOldTail()=runBlocking {fixture();flip(side("-wal"),40);blocked()}
    @Test fun mainAndWalPageSizesMustAgree()=runBlocking {fixture();RandomAccessFile(original,"rw").use{it.seek(16);it.writeShort(8192)};blocked()}
    @Test fun missingWalWithShmDoesNotCreateOrOpenEmptyReplacement()=runBlocking {fixture();side("-wal").delete();blocked();assertTrue(side("-shm").isFile)}
    @Test fun nonemptyRollbackJournalIsPreservedAndBlocked()=runBlocking {fixture();side("-journal").writeText("unverified rollback evidence");val before=hashes();blocked();sealedEquals(before)}
    @Test fun noSpaceForSealLeavesOriginalAndFailureEvidence()=runBlocking {fixture();blocked({0L});assertFalse(File(seals().last(),"seal-manifest.json").exists())}
    @Test fun secondCopyFailureDoesNotOpenOrPrunePartialEvidence()=runBlocking {fixture();var n=0;blocked(fault={if(it=="seal-copy"&&++n==2)throw java.io.IOException("synthetic")});assertTrue(File(seals().last(),"dailyflow.db").isFile)}
    @Test fun copiedBytesMustPassIndependentHashVerification()=runBlocking {fixture();var once=true;blocked(fault={if(it=="seal-verify"&&once){once=false;File(seals().last(),"dailyflow.db").appendText("tampered working seal")}})}
    @Test fun changesAfterSealingStopBeforeNativeOriginalAccess()=runBlocking {fixture();val before=hashes();val db=builder(fault={if(it=="after-seal")side("-wal").appendBytes(byteArrayOf(1))});try{try{db.taskDao().taskCount();fail()}catch(_:BackupFailure){}}finally{db.close()};assertEquals(before.getValue("dailyflow.db"),BackupFormat.sha(original));assertEquals(before.getValue("dailyflow.db-wal"),BackupFormat.sha(File(seals().last(),"dailyflow.db-wal")));assertTrue(DatabaseOpenSafety.blocked(ctx,"dailyflow.db"))}
    @Test fun repeatedStartsDoNotOverwriteOrDeletePriorSeal()=runBlocking {fixture();flip(side("-wal"),24);blocked();val directory=seals().single();val stored=directory.listFiles()!!.associate{it.name to BackupFormat.sha(it)};blocked();assertEquals(1,seals().size);assertEquals(stored,directory.listFiles()!!.associate{it.name to BackupFormat.sha(it)})}
    @Test fun existingForensicDirectorySurvivesSuccessfulOpen()=runBlocking {fixture();val old=File(ctx.filesDir,"data-rescue/preflight-previous").apply{mkdirs()};File(old,"evidence.bin").writeText("do not prune");val before=BackupFormat.sha(File(old,"evidence.bin"));val db=builder();try{assertEquals(2,db.taskDao().taskCount())}finally{db.close()};assertEquals(before,BackupFormat.sha(File(old,"evidence.bin")));assertTrue(seals().size>=2)}
    @Test fun anotherManagedConnectionCannotRaceTheCapture()=runBlocking {fixture();val first=builder();try{assertEquals(2,first.taskDao().taskCount());val before=hashes();val second=builder();try{try{second.taskDao().taskCount();fail()}catch(_:BackupFailure){}}finally{second.close()};assertEquals(before,hashes());assertEquals(2,first.taskDao().taskCount())}finally{first.close()}}
    @Test fun copyCheckFailureRetainsRawEvidence()=runBlocking {fixture();val before=hashes();blocked(fault={if(it=="before-copy-check")throw java.io.IOException("synthetic probe failure")});sealedEquals(before)}
    @Test fun arbitraryWalGarbageIsNotInterpretedAsNoTransactions()=runBlocking {fixture();side("-wal").writeText("damaged WAL with potentially salvageable bytes");blocked()}
    @Test fun emptyWalIsAnUncertainCompanionNotARecoverySuccess()=runBlocking {fixture();side("-wal").writeBytes(byteArrayOf());blocked()}
    @Test fun blockedLiveConnectionDoesNotCheckpointOrExposeFurtherReads()=runBlocking {
        fixture();val db=builder();assertEquals(2,db.taskDao().taskCount());val before=hashes()
        DatabaseOpenSafety.block(ctx,"dailyflow.db",null,"RUNTIME_CORRUPTION")
        try{db.taskDao().taskCount();fail("blocked live read")}catch(_:BackupFailure){}
        try{db.close();fail("unsafe native close")}catch(_:BackupFailure){}
        assertEquals(before,hashes())
        // Synthetic connection stays protected until this isolated Robolectric fork ends.
    }
    @Test fun nativeOpenFailureDoesNotRunOuterCheckpointCleanup()=runBlocking {
        fixture();val sealedBefore=hashes();var atFailure:Map<String,String>?=null
        val db=builder(fault={if(it=="after-native-open"){atFailure=hashes();throw java.io.IOException("synthetic native open failure")}})
        try{db.taskDao().taskCount();fail("native callback must fail")}catch(_:Exception){}
        assertNotNull(atFailure);assertTrue(DatabaseOpenSafety.blocked(ctx,"dailyflow.db"))
        assertEquals(atFailure,hashes());sealedEquals(sealedBefore)
        try{db.taskDao().taskCount();fail("retry must stay blocked")}catch(_:BackupFailure){}
        try{db.close();fail("damaged connection must not close")}catch(_:BackupFailure){}
        assertEquals(atFailure,hashes())
    }
    @Test fun frameworkCallbackFailureKeepsImmutablePreflightSealAndBlock()=runBlocking {
        fixture();val before=hashes();var injected=false
        val db=builder(fault={if(it=="inside-native-open"){injected=true;throw java.io.IOException("synthetic callback failure")}})
        try{db.taskDao().taskCount();fail("framework callback must fail")}catch(_:Exception){}
        assertTrue(injected);assertTrue(DatabaseOpenSafety.blocked(ctx,"dailyflow.db"))
        sealedEquals(before)
        try{db.taskDao().taskCount();fail("failed native open must stay blocked")}catch(_:BackupFailure){}
        sealedEquals(before)
        // The framework may already have closed its original handle; the raw seal is immutable.
    }
}
