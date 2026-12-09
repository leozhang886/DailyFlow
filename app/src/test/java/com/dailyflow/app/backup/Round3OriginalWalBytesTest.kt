package com.dailyflow.app.backup
import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.dailyflow.app.data.DailyFlowDatabase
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
class Round3OriginalWalBytesTest {
 @Test fun archivedFirstAuditFaultBytesRemainBlockedAndByteIdentical()=runBlocking {
  val ctx=ApplicationProvider.getApplicationContext<Context>();val audit=File(System.getProperty("user.dir")).parentFile.parentFile
  val input=File(audit,"inputs/original-round1-wal");val out=File(System.getProperty("user.dir"),"build/round3-audit-evidence/original-first-audit-wal").apply{mkdirs()}
  val main=ctx.getDatabasePath("dailyflow.db");main.parentFile!!.mkdirs();for(suffix in listOf("","-wal","-shm")){val original=File(input,"dailyflow.db$suffix");assertTrue(original.isFile);original.copyTo(File(main.path+suffix))}
  val before=Round2AuditSupport.hashes(main);val control=Round2AuditSupport.copyGroup(main,File(out,"control-known-fault-undone"))
  // Undo only the documented one-bit injection on an independent control copy.
  RandomAccessFile(File(control.path+"-wal"),"rw").use{it.seek(24);val b=it.readByte();it.seek(24);it.writeByte(b.toInt() xor 1)}
  val native=SQLiteDatabase.openDatabase(control.path,null,SQLiteDatabase.OPEN_READWRITE);val tasks=native.rawQuery("SELECT count(*) FROM tasks",null).use{it.moveToFirst();it.getInt(0)};native.close();assertEquals(2,tasks)
  var rejected=false;val db=DailyFlowDatabase.open(ctx);try{try{db.taskDao().taskCount()}catch(_:BackupFailure){rejected=true}}finally{db.close()}
  val after=Round2AuditSupport.hashes(main);val seals=File(ctx.filesDir,"data-rescue").listFiles()!!.filter{it.name.startsWith("preflight-")};assertEquals(1,seals.size)
  for((name,sha)in before)assertEquals(sha,BackupFormat.sha(File(seals.single(),name)))
  Round2AuditSupport.copyGroup(main,File(out,"raw-after"));seals.single().copyRecursively(File(out,"sealed"))
  File(out,"observation.json").writeText(JSONObject().put("source","Byte-for-byte first-round archived before-fault-outcome files; originals not opened").put("controlTasks",tasks).put("rejected",rejected).put("before",JSONObject(before)).put("after",JSONObject(after)).put("seals",seals.size).toString(),Charsets.UTF_8)
  assertTrue(rejected);assertEquals(before,after)
 }
}
