package com.dailyflow.app.data

internal inline fun <T> DailyFlowDatabase.useTestDatabase(block: (DailyFlowDatabase) -> T): T =
    try { block(this) } finally { close() }
