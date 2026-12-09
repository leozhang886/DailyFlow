package com.dailyflow.app.backup

import android.util.AtomicFile
import java.io.File
import org.json.JSONObject

/** Separate from the immutable recovery journal; an old worker cannot acknowledge a newer token. */
internal object SyncProgress {
    private fun path(directory:File,token:String):AtomicFile {
        requireBackup(token.matches(Regex("[0-9a-f]{32}\\.[0-9a-f]{64}")))
        return AtomicFile(File(directory,"progress-${token.substringBefore('.')}.json"))
    }
    @Synchronized fun read(directory:File,token:String):String? {
        val file=path(directory,token);if(!file.baseFile.exists()&&!File(file.baseFile.path+".bak").exists())return null
        requireBackup(file.baseFile.length()<=2048 && File(file.baseFile.path+".bak").length()<=2048)
        val json=JSONObject(file.openRead().use{it.readBytes()}.toString(Charsets.UTF_8))
        requireBackup(json.getString("token")==token)
        return json.getString("state").also{requireBackup(it in setOf("QUEUED","COMPLETE","FAILED"))}
    }
    @Synchronized fun write(directory:File,token:String,state:String) {
        requireBackup(state in setOf("QUEUED","COMPLETE","FAILED"))
        val target=path(directory,token)
        val journal=File(directory,"sync-${token.substringBefore('.')}.json")
        requireBackup(journal.isFile && BackupFormat.sha(journal)==token.substringAfter('.'))
        ActiveDatabase.writeAtomic(target,JSONObject().put("token",token).put("state",state).toString().toByteArray(Charsets.UTF_8))
    }
}
