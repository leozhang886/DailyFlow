package com.dailyflow.app.backup
import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.json.JSONObject
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],application=Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class Round2RestartVerifyTest {
 @Test fun newJvmMustReadPersistentBlockBeforeSelectingDatabase() {
  val ctx=Round2AuditSupport.stableContext(ApplicationProvider.getApplicationContext<Context>());val expected=JSONObject(File(Round2AuditSupport.shared(),"expected.json").readText(Charsets.UTF_8));assertNotEquals(expected.getString("jvm"),Round2AuditSupport.pid)
  val key=DatabaseLease.key(ctx,"dailyflow.db");val cacheBefore=DatabaseOpenSafety.liveBlocked(key);assertFalse(cacheBefore)
  val hashes=expected.getJSONObject("hashes");val before=hashes.keys().asSequence().associateWith{hashes.getString(it)};var rejected=false
  try{ActiveDatabase.selectedName(ctx)}catch(_:BackupFailure){rejected=true}
  val after=Round2AuditSupport.hashes(ctx.getDatabasePath("dailyflow.db"));Round2AuditSupport.record("P0-restart-verify","Verify persistence with a separate JVM and empty cache","Same files and blocker from previous JVM","Startup selection rejects; raw hashes unchanged",JSONObject().put("previousJvm",expected.getString("jvm")).put("cacheBefore",cacheBefore).put("rejected",rejected).put("before",JSONObject(before)).put("after",JSONObject(after)))
  assertTrue(rejected);assertEquals(before,after);assertTrue(DatabaseOpenSafety.liveBlocked(key))
 }
}
