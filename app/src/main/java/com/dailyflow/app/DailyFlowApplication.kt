package com.dailyflow.app

import android.app.Application
import com.dailyflow.app.data.DailyFlowDatabase
import com.dailyflow.app.data.RoomTaskRepository
import com.dailyflow.app.domain.TaskRepository

class DailyFlowApplication : Application() {
    val database: DailyFlowDatabase by lazy { DailyFlowDatabase.open(this) }
    val repository: TaskRepository by lazy { RoomTaskRepository(database) }
}
