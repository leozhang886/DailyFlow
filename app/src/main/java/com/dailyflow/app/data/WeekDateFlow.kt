package com.dailyflow.app.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow

/** Observe system clock changes only while a week read is subscribed. */
internal fun weekClockChanges(context: Context): Flow<Unit> = callbackFlow {
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { trySend(Unit) }
    }
    val filter = IntentFilter().apply {
        addAction(Intent.ACTION_DATE_CHANGED)
        addAction(Intent.ACTION_TIME_CHANGED)
        addAction(Intent.ACTION_TIMEZONE_CHANGED)
    }
    if (Build.VERSION.SDK_INT >= 33) {
        context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
    } else {
        // These three broadcasts are protected system actions on older Android versions.
        context.registerReceiver(receiver, filter)
    }
    trySend(Unit)
    awaitClose { context.unregisterReceiver(receiver) }
}.conflate()

@OptIn(ExperimentalCoroutinesApi::class)
internal fun weekLocalDates(clock: Clock, changes: Flow<Unit>): Flow<LocalDate> =
    changes.flatMapLatest {
        flow {
            while (true) {
                val now = clock.instant().atZone(clock.zone)
                val date = now.toLocalDate()
                val nextMidnight = date.plusDays(1).atStartOfDay(now.zone).toInstant()
                emit(date)
                delay(Duration.between(clock.instant(), nextMidnight).toMillis().coerceAtLeast(1L))
            }
        }
    }.distinctUntilChanged()
