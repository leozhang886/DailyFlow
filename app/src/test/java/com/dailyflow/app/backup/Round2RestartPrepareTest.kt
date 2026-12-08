package com.dailyflow.app.backup
import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],application=Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class Round2RestartPrepareTest {
 @Test fun badWalCreatesDurableBlockForAnotherJvm()=runBlocking {
  val base=ApplicationProvider.getApplicationContext<Context>();val ctx=Round2AuditSupport.stableContext(base);val main=ctx.getDatabasePath("dailyflow.db");assertFalse(main.exists());Round2AuditSupport.seedWal(base,main)
  val control=Round2AuditSupport.controlCount(main,"P0-restart-prepare");assertEquals(2,control)
  RandomAccessFile(File(main.path+"-wal"),"rw").use{it.seek(24);val old=it.readByte();it.seek(24);it.writeByte(old.toInt() xor 1)}
  val before=Round2AuditSupport.hashes(main);Round2AuditSupport.copyGroup(main,File(Round2AuditSupport.root("P0-restart-prepare"),"raw-before"));var rejected=false
  DatabaseLease.acquire(ctx,"dailyflow.db").use{lease->try{DatabaseOpenSafety.verify(ctx,"dailyflow.db",lease,{Long.MAX_VALUE})}catch(_:BackupFailure){rejected=true}}
  File(Round2AuditSupport.shared(),"expected.json").writeText(JSONObject().put("jvm",Round2AuditSupport.pid).put("hashes",JSONObject(before)).toString(),Charsets.UTF_8)
  Round2AuditSupport.record("P0-restart-prepare","Prepare a real cross-JVM startup failure","Original single-byte header corruption after two-task control","Reject and persist blocker, preserve raw group",JSONObject().put("controlTasks",control).put("rejected",rejected).put("blocked",DatabaseOpenSafety.blocked(ctx,"dailyflow.db")).put("hashesExact",before==Round2AuditSupport.hashes(main)))
  assertTrue(rejected);assertTrue(DatabaseOpenSafety.blocked(ctx,"dailyflow.db"));assertEquals(before,Round2AuditSupport.hashes(main))
 }
}
