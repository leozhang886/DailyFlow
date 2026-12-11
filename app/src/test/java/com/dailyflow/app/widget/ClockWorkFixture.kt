package com.dailyflow.app.widget

import android.content.Context
import android.os.Looper
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.impl.WorkManagerImpl
import androidx.work.impl.TestWorkManagerImpl
import androidx.work.impl.utils.taskexecutor.SerialExecutor
import androidx.work.impl.utils.taskexecutor.TaskExecutor
import androidx.work.impl.utils.taskexecutor.WorkManagerTaskExecutor
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.robolectric.Shadows.shadowOf

/** Owns only this probe's WorkManager. Queue assertions happen before worker startup. */
internal class ClockWorkFixture(context: Context) : AutoCloseable {
    private val taskThreads = Executors.newSingleThreadExecutor()
    private val workerThreads = Executors.newSingleThreadExecutor()
    private val realTasks = WorkManagerTaskExecutor(taskThreads)
    private val previous = WorkManagerImpl.getInstance()
    private val gate = MainGate(realTasks.mainThreadExecutor)
    private val tasks = object : TaskExecutor {
        override fun getMainThreadExecutor(): Executor = gate
        override fun getSerialTaskExecutor(): SerialExecutor = realTasks.serialTaskExecutor
    }
    val work: WorkManagerImpl = try {
        TestWorkManagerImpl(context, Configuration.Builder()
            .setExecutor(workerThreads).setTaskExecutor(taskThreads).build(), tasks)
    } catch (e: Throwable) {
        workerThreads.shutdownNow()
        taskThreads.shutdownNow()
        throw e
    }
    private var closed = false
    var closedCleanly = false
        private set
    var delegateRestored = false
        private set
    var statesAfterCancel: Map<String, List<WorkInfo>> = emptyMap()
        private set
    val queuedMainTasks: Int get() = gate.size
    val ownedExecutorsTerminated: Boolean get() = taskThreads.isTerminated && workerThreads.isTerminated

    init { WorkManagerImpl.setDelegate(work) }

    fun infos(name: String): List<WorkInfo> = work.getWorkInfosForUniqueWork(name).get(10, TimeUnit.SECONDS)
    fun releaseWorkers() = gate.release()

    fun awaitStartupQueued() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (gate.size == 0) {
            val fence = CompletableFuture<Unit>()
            realTasks.serialTaskExecutor.execute { fence.complete(Unit) }
            fence.get(10, TimeUnit.SECONDS)
            check(System.nanoTime() < deadline) { "Worker startup was not queued" }
            Thread.yield()
        }
    }

    /** Pump the real main looper while awaiting an actual terminal WorkInfo, without sleeps. */
    fun awaitRefreshSuccess(): List<WorkInfo> {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            val values = infos(WidgetUpdates.REFRESH_WORK)
            if (values.any { it.state.isFinished }) {
                check(values.single().state == WorkInfo.State.SUCCEEDED) { "Refresh did not succeed: $values" }
                return values
            }
            check(System.nanoTime() < deadline) { "Refresh did not reach a terminal state" }
            Thread.yield()
        }
    }

    private fun drain() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        do {
            shadowOf(Looper.getMainLooper()).idle()
            val fence = CompletableFuture<Unit>()
            realTasks.serialTaskExecutor.execute { fence.complete(Unit) }
            fence.get(10, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            check(System.nanoTime() < deadline) { "WorkManager did not become idle" }
        } while (realTasks.serialTaskExecutor.hasPendingTasks() || !shadowOf(Looper.getMainLooper()).isIdle)
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            work.cancelAllWork().result.get(10, TimeUnit.SECONDS)
            releaseWorkers()
            drain()
            statesAfterCancel = listOf(WidgetUpdates.REFRESH_WORK, WidgetUpdates.PERIODIC_WORK).associateWith(::infos)
            check(statesAfterCancel.values.flatten().all { it.state.isFinished })
            check(gate.size == 0)
            closedCleanly = true
        } finally {
            WorkManagerImpl.setDelegate(previous)
            delegateRestored = WorkManagerImpl.getInstance() === previous
            check(delegateRestored)
            workerThreads.shutdown()
            taskThreads.shutdown()
            try {
                check(workerThreads.awaitTermination(10, TimeUnit.SECONDS))
                check(taskThreads.awaitTermination(10, TimeUnit.SECONDS))
            } finally {
                work.workDatabase.close()
            }
        }
    }

    private class MainGate(private val target: Executor) : Executor {
        private val pending = ArrayDeque<Runnable>()
        private var released = false
        val size: Int get() = synchronized(this) { pending.size }
        override fun execute(command: Runnable) = synchronized(this) {
            if (released) target.execute(command) else pending.addLast(command)
        }
        fun release() = synchronized(this) {
            released = true
            while (pending.isNotEmpty()) target.execute(pending.removeFirst())
        }
    }
}
