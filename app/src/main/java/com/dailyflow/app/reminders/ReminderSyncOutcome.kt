package com.dailyflow.app.reminders

enum class ReminderSyncStatus { SYNCHRONIZED, ACCEPTED, QUEUED, PARTIAL, FAILED, NOT_NEEDED }
data class ReminderSyncOutcome(val status:ReminderSyncStatus,val accepted:Int=0,val failed:Int=0,val pending:Int=0,val message:String,val generation:String?=null) {
    val completed get()=failed==0 && pending==0 && status in setOf(ReminderSyncStatus.SYNCHRONIZED,ReminderSyncStatus.ACCEPTED,ReminderSyncStatus.NOT_NEEDED)
}
