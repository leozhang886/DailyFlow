package com.dailyflow.app.widget.diagnostic

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 31, 35])
class WidgetDiagnosticJournalTest {
    @Test fun boundedEventsKeepFactoryStateAndSecondReader() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val journal = WidgetDiagnosticJournal.from(context)
        val sample = journal.begin(9001, "host_test")
        journal.trace(sample, DiagnosticProbe.FIXED, DiagnosticEvent.FACTORY_CREATED)
        repeat(210) { n -> journal.trace(sample, DiagnosticProbe.FIXED, DiagnosticEvent.GET_COUNT, n) }
        val reopened = WidgetDiagnosticJournal.from(context).report(intArrayOf(9001))
        assertTrue(reopened.contains("Factory callback recorded"))
        assertFalse(reopened.contains("FIXED FACTORY_CREATED"))
        assertEquals(192, reopened.lineSequence().count { "FIXED GET_COUNT" in it })
        assertTrue(reopened.contains("GET_COUNT value=209"))
    }

    @Config(sdk = [28])
    @Test fun journalCheckpoint() {
        val checkpoint = System.getenv("WIDGET_DIAG_TEST_CHECKPOINT")
        val mode = System.getenv("WIDGET_DIAG_CHECKPOINT_MODE")
        val directory = if (checkpoint == null) {
            val context = ApplicationProvider.getApplicationContext<Context>()
            File(context.noBackupFilesDir, "checkpoint")
        } else File(checkpoint)
        val pid = File(directory, "writer-process.txt")
        if (mode != "read") {
            check(directory.mkdir())
            val journal = WidgetDiagnosticJournal(directory)
            val sample = journal.begin(9101, "checkpoint")
            journal.trace(sample, DiagnosticProbe.FIXED, DiagnosticEvent.FACTORY_CREATED)
            journal.trace(sample, DiagnosticProbe.FIXED, DiagnosticEvent.GET_COUNT, 5)
            pid.writeText(hostProcessId().toString())
        }
        if (mode == "read") assertNotEquals(pid.readText().toLong(), hostProcessId())
        val report = WidgetDiagnosticJournal(directory).report(intArrayOf(9101))
        assertTrue(report.contains("Factory callback recorded"))
        assertTrue(report.contains("GET_COUNT value=5"))
    }
    private fun hostProcessId(): Long {
        val process = Class.forName("java.lang.ProcessHandle")
        return process.getMethod("pid").invoke(process.getMethod("current").invoke(null)) as Long
    }
}
