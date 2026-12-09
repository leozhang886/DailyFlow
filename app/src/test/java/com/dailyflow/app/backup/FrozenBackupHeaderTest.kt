package com.dailyflow.app.backup

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class FrozenBackupHeaderTest {
    @Test fun FC12_allKnownFormatSchemaAndAttachmentCombinationsRequireExactMatch() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val manifest = File(app.cacheDir, "SYNTHETIC-fc12-manifest.json")
        val supported = mapOf(1 to 5, 2 to 6, 3 to 6, 4 to 7, 5 to 7)
        var allowed = 0
        var rejected = 0
        for (format in 0..6) for (schema in 0..8) for (attachment in listOf(false, true)) {
            val counts = JSONObject()
            BackupSchema.tablesFor(if (schema in 5..7) schema else 7).forEach { counts.put(it.name, 0) }
            val json = JSONObject().put("backupFormatVersion",format).put("appVersion","SYNTHETIC")
                .put("versionCode",1).put("databaseSchemaVersion",schema).put("createdAt","2026-01-01T00:00:00Z")
                .put("description","synthetic header for local verification").put("recordCounts",counts)
                .put("dataSha256","a".repeat(64))
            if (attachment) json.put("conflictBundleSha256","b".repeat(64))
            manifest.writeText(json.toString())
            val expected = supported[format] == schema && attachment == (format in listOf(3,5))
            val parsed = runCatching { BackupFormat.readManifest(manifest) }
            if (expected) {
                val view = parsed.getOrThrow()
                assertEquals(format, view.backupFormatVersion)
                assertEquals(schema, view.databaseSchemaVersion)
                assertEquals(if (attachment) "b".repeat(64) else null,view.conflictBundleSha256)
                assertEquals(counts.length(),view.counts.size)
                allowed++
            } else {
                assertTrue("format="+format+" schema="+schema+" attachment="+attachment, parsed.exceptionOrNull() is BackupFailure)
                rejected++
            }
        }
        assertEquals(5,allowed)
        assertEquals(121,rejected)
    }
}

