package com.dailyflow.app.backup

import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import com.dailyflow.app.data.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDate
import java.util.UUID
import org.json.JSONObject

internal object Round2AuditSupport {
    val pid: String get() {
        val bean=Class.forName("java.lang.management.ManagementFactory").getMethod("getRuntimeMXBean").invoke(null)
        return Class.forName("java.lang.management.RuntimeMXBean").getMethod("getName").invoke(bean) as String
    }
    fun root(id:String)=File(System.getProperty("user.dir"),"build/round2-independent-evidence/$id").apply{check(mkdirs()||isDirectory)}
    fun record(id:String,purpose:String,condition:String,expected:String,actual:JSONObject){
        File(root(id),"observation.json").writeText(JSONObject().put("id",id).put("purpose",purpose).put("condition",condition).put("expected",expected).put("actual",actual).put("jvm",pid).toString(),Charsets.UTF_8)
    }
    fun files(main:File)=listOf("","-wal","-shm","-journal").map{File(main.path+it)}.filter{it.isFile}
    fun hashes(main:File)=files(main).associate{it.name to BackupFormat.sha(it)}
    fun copyGroup(main:File,directory:File):File {check(directory.mkdirs()||directory.isDirectory);for(f in files(main)){val t=File(directory,f.name);check(!t.exists());f.copyTo(t)};return File(directory,main.name)}
    suspend fun seedWal(ctx:Context,main:File){
        main.parentFile!!.mkdirs();val name="round2-seed-${UUID.randomUUID()}.db";val db=DailyFlowDatabase.open(ctx,name)
        db.taskDao().insertTask(TaskEntity("base","round2 synthetic base","audit fixture",LocalDate.of(2030,1,1),createdAt=1,updatedAt=1));db.close()
        val source=ctx.getDatabasePath(name);val writer=SQLiteDatabase.openDatabase(source.path,null,SQLiteDatabase.OPEN_READWRITE)
        writer.enableWriteAheadLogging();writer.rawQuery("PRAGMA wal_autocheckpoint=0",null).use{while(it.moveToNext()){}}
        writer.execSQL("INSERT INTO tasks(id,title,note,startDate,sortOrder,createdAt,updatedAt,priority,stateRevision) VALUES('wal','round2 synthetic WAL','audit fixture',0,0,1,1,0,0)")
        for(f in files(source)){val suffix=f.name.removePrefix(source.name);f.copyTo(File(main.path+suffix))};writer.close();check(File(main.path+"-wal").length()>32)
    }
    fun controlCount(main:File,id:String):Int {val copy=copyGroup(main,File(root(id),"native-control"));return SQLiteDatabase.openDatabase(copy.path,null,SQLiteDatabase.OPEN_READWRITE).use{db->db.rawQuery("SELECT count(*) FROM tasks",null).use{c->check(c.moveToFirst());c.getInt(0)}}}
    fun rewriteBigEndianWal(file:File){
        val data=file.readBytes();val be=ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);val pages=be.getInt(8);be.putInt(0,0x377f0683)
        var a=0L;var b=0L
        fun feed(offset:Int,length:Int){for(i in offset until offset+length step 8){a=(a+(be.getInt(i).toLong() and 0xffffffffL)+b) and 0xffffffffL;b=(b+(be.getInt(i+4).toLong() and 0xffffffffL)+a) and 0xffffffffL}}
        feed(0,24);be.putInt(24,a.toInt());be.putInt(28,b.toInt());var off=32
        while(off<data.size){feed(off,8);feed(off+24,pages);be.putInt(off+16,a.toInt());be.putInt(off+20,b.toInt());off+=pages+24};check(off==data.size);file.writeBytes(data)
    }
    fun shared()=File(System.getProperty("user.dir"),"build/round2-restart-fixture").apply{check(mkdirs()||isDirectory)}
    fun stableContext(base:Context):Context=object:ContextWrapper(base){
        private val fixed=shared()
        override fun getApplicationContext():Context=this
        override fun getFilesDir()=File(fixed,"files").apply{mkdirs()}
        override fun getCacheDir()=File(fixed,"cache").apply{mkdirs()}
        override fun getDatabasePath(name:String)=File(fixed,"databases/$name").apply{parentFile!!.mkdirs()}
    }
}
