package com.dailyflow.app.backup

import java.io.File
import java.io.RandomAccessFile

/** Validates untouched WAL bytes before any SQLite API can discard an invalid tail. */
internal object WalEvidence {
    data class Result(val frames: Long, val committedPages: Long, val pageSize: Int)
    private const val MASK = 0xffffffffL
    private fun word(bytes: ByteArray, offset: Int, little: Boolean = false): Long {
        var value = 0L
        for (i in 0..3) value = (value shl 8) or (bytes[offset + if (little) 3-i else i].toLong() and 255)
        return value
    }
    private class Checksum(private val little: Boolean) {
        var a = 0L; var b = 0L
        fun add(bytes: ByteArray, length: Int) {
            requireBackup(length % 8 == 0)
            for (i in 0 until length step 8) { a = (a + word(bytes,i,little) + b) and MASK; b = (b + word(bytes,i+4,little) + a) and MASK }
        }
    }
    /** A SHM is derived state. Only an independently verified WAL may justify ignoring it. */
    fun checkedWal(main: File): File? {
        val wal = File(main.path + "-wal")
        val shm = File(main.path + "-shm")
        val journal = File(main.path + "-journal")
        val members = listOf(main, wal, shm, journal)
        requireBackup(members.all { DatabaseFileLifecycle.absent(it) || DatabaseFileLifecycle.regular(it) },
            "数据库文件类型或可读性未确认")
        requireBackup(DatabaseFileLifecycle.regular(main), "主数据库缺失")
        val walPresent = DatabaseFileLifecycle.regular(wal)
        val shmPresent = DatabaseFileLifecycle.regular(shm)
        requireBackup(!shmPresent || walPresent, "SHM存在但WAL缺失")
        requireBackup(!walPresent || wal.length() >= 32L, "WAL文件头为空或不完整")
        requireBackup(journal.length() == 0L, "存在未确认的回滚日志")
        return wal.takeIf { walPresent }
    }

    fun materialize(main: File, wal: File?, image: File, available: () -> Long): Result {
        val header = ByteArray(100)
        main.inputStream().use { input -> requireBackup(input.read(header) == header.size) }
        requireBackup(header.copyOfRange(0,16).contentEquals("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)), "主库文件头无效")
        val shortSize = ((header[16].toInt() and 255) shl 8) or (header[17].toInt() and 255)
        val pageSize = if (shortSize == 1) 65536 else shortSize
        requireBackup(pageSize in 512..65536 && pageSize and (pageSize-1) == 0 && main.length() % pageSize == 0L, "主库页边界无效")
        if (wal == null) {
            BackupDiskSpace.requireAvailable(available(), main.length() + BackupDiskSpace.RESERVE)
            main.copyTo(image); return Result(0, main.length()/pageSize, pageSize)
        }
        requireBackup(wal.length() >= 32, "WAL文件头不完整")
        RandomAccessFile(wal,"r").use { source ->
            val h = ByteArray(32); source.readFully(h)
            val magic = word(h,0)
            requireBackup(magic == 0x377f0682L || magic == 0x377f0683L, "WAL格式未知")
            requireBackup(word(h,4) == 3007000L && word(h,8) == pageSize.toLong(), "WAL版本或页大小不匹配")
            val sum = Checksum(magic == 0x377f0682L); sum.add(h,24)
            requireBackup(sum.a == word(h,24) && sum.b == word(h,28), "WAL文件头校验失败")
            val frameSize = pageSize + 24L
            requireBackup((wal.length()-32) % frameSize == 0L, "WAL存在未验证的残缺尾部")
            val count = (wal.length()-32)/frameSize; val fh = ByteArray(24); val page = ByteArray(pageSize)
            var committed = 0L; var pages = main.length()/pageSize
            for (i in 1..count) {
                source.readFully(fh); source.readFully(page)
                requireBackup(word(fh,0) in 1..0xfffffffeL, "WAL页号无效")
                requireBackup(word(fh,8) == word(h,16) && word(fh,12) == word(h,20), "WAL帧代际不一致")
                sum.add(fh,8); sum.add(page,pageSize)
                requireBackup(sum.a == word(fh,16) && sum.b == word(fh,20), "WAL帧校验失败")
                if (word(fh,4) != 0L) { committed = i; pages = word(fh,4); requireBackup(pages in 1..0xfffffffeL, "WAL提交大小无效") }
            }
            // A torn/uncommitted or stale generation tail is deliberately blocked, never silently dropped.
            requireBackup(count == 0L || committed == count, "WAL尾部未能确认完整提交，需要人工处理")
            val size = pages * pageSize
            BackupDiskSpace.requireAvailable(available(), maxOf(size, main.length()) + BackupDiskSpace.RESERVE)
            main.copyTo(image)
            RandomAccessFile(image,"rw").use { target ->
                target.setLength(size); source.seek(32)
                for (i in 1..committed) {
                    source.readFully(fh); source.readFully(page); val number = word(fh,0)
                    if (number <= pages) { target.seek((number-1)*pageSize); target.write(page) }
                }
                target.fd.sync()
            }
            return Result(committed,pages,pageSize)
        }
    }
}
