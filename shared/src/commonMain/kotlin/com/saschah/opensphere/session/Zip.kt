package com.saschah.opensphere.session

import okio.FileHandle
import okio.FileSystem
import okio.Path
import okio.buffer
import okio.use

/**
 * Writes a ZIP archive with every entry stored, not deflated: what goes in is
 * mostly JPEG, which does not shrink, and a stored writer is a page of code
 * that runs the same on Android and iOS. Each entry is streamed once; its CRC
 * and size are patched into the local header afterwards. No ZIP64, so the
 * archive must stay under 4 GiB.
 */
class ZipWriter(private val fs: FileSystem, path: Path) : AutoCloseable {
    private class Entry(val name: ByteArray, val crc: Int, val size: Int, val offset: Int, val time: Int, val date: Int)

    private val handle: FileHandle
    private var pos = 0L
    private val entries = ArrayList<Entry>()
    private var closed = false

    init {
        if (fs.exists(path)) fs.delete(path)
        handle = fs.openReadWrite(path, mustCreate = true)
    }

    /** Adds the file at [src] as [name] ("dir/file.ext", forward slashes). */
    fun addFile(name: String, src: Path, modifiedMillis: Long? = fs.metadataOrNull(src)?.lastModifiedAtMillis) {
        fs.source(src).buffer().use { source ->
            addStream(name, modifiedMillis) { sink ->
                val buf = ByteArray(BUFFER)
                while (true) {
                    val n = source.read(buf, 0, buf.size)
                    if (n <= 0) break
                    sink(buf, n)
                }
            }
        }
    }

    fun addBytes(name: String, bytes: ByteArray, modifiedMillis: Long? = null) {
        addStream(name, modifiedMillis) { sink -> if (bytes.isNotEmpty()) sink(bytes, bytes.size) }
    }

    fun addText(name: String, text: String, modifiedMillis: Long? = null) = addBytes(name, text.encodeToByteArray(), modifiedMillis)

    private fun addStream(name: String, modifiedMillis: Long?, body: ((ByteArray, Int) -> Unit) -> Unit) {
        check(!closed) { "closed" }
        val nameBytes = name.encodeToByteArray()
        val (time, date) = dosTime(modifiedMillis)
        val headerAt = pos
        writeLocalHeader(nameBytes, time, date, crc = 0, size = 0)
        val crc = Crc32()
        var size = 0L
        body { buf, n ->
            crc.update(buf, 0, n)
            write(buf, 0, n)
            size += n
        }
        require(size < LIMIT && pos < LIMIT) { "$name: the archive would exceed 4 GiB" }
        // Patch CRC-32, compressed size and size (offsets 14, 18, 22 of the local header).
        val patch = Bytes(12).int(crc.value).int(size.toInt()).int(size.toInt())
        handle.write(headerAt + 14, patch.array, 0, patch.length)
        entries += Entry(nameBytes, crc.value, size.toInt(), headerAt.toInt(), time, date)
    }

    private fun writeLocalHeader(name: ByteArray, time: Int, date: Int, crc: Int, size: Int) {
        val b = Bytes(30 + name.size)
            .int(0x04034b50).short(VERSION).short(FLAG_UTF8).short(0)
            .short(time).short(date).int(crc).int(size).int(size)
            .short(name.size).short(0).bytes(name)
        write(b.array, 0, b.length)
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            val cdAt = pos
            for (e in entries) {
                val b = Bytes(46 + e.name.size)
                    .int(0x02014b50).short(VERSION or (3 shl 8)).short(VERSION).short(FLAG_UTF8).short(0)
                    .short(e.time).short(e.date).int(e.crc).int(e.size).int(e.size)
                    .short(e.name.size).short(0).short(0).short(0).short(0)
                    .int(0x81A4 shl 16) // -rw-r--r--
                    .int(e.offset).bytes(e.name)
                write(b.array, 0, b.length)
            }
            val cdSize = pos - cdAt
            require(pos < LIMIT && entries.size < 0xFFFF) { "the archive is too large for ZIP without ZIP64" }
            val end = Bytes(22)
                .int(0x06054b50).short(0).short(0).short(entries.size).short(entries.size)
                .int(cdSize.toInt()).int(cdAt.toInt()).short(0)
            write(end.array, 0, end.length)
            handle.flush()
        } finally {
            handle.close()
        }
    }

    private fun write(buf: ByteArray, off: Int, n: Int) {
        handle.write(pos, buf, off, n)
        pos += n
    }

    /** Little-endian builder. */
    private class Bytes(capacity: Int) {
        val array = ByteArray(capacity)
        var length = 0
        fun short(v: Int) = apply {
            array[length++] = v.toByte()
            array[length++] = (v ushr 8).toByte()
        }
        fun int(v: Int) = apply {
            for (i in 0 until 4) array[length++] = (v ushr (8 * i)).toByte()
        }
        fun bytes(b: ByteArray) = apply {
            b.copyInto(array, length)
            length += b.size
        }
    }

    companion object {
        private const val BUFFER = 256 * 1024
        private const val VERSION = 20
        private const val FLAG_UTF8 = 0x0800
        private const val LIMIT = 0xFFFFFFFFL

        /** MS-DOS time and date fields (UTC; DOS has no zone) for epoch milliseconds. */
        fun dosTime(epochMillis: Long?): Pair<Int, Int> {
            if (epochMillis == null || epochMillis < 315_532_800_000L) return 0 to ((0 shl 9) or (1 shl 5) or 1)
            val secs = epochMillis / 1000
            val days = secs.floorDiv(86_400L)
            val sod = secs - days * 86_400L
            // Civil date from days since 1970-01-01 (Howard Hinnant's algorithm).
            val z = days + 719_468
            val era = z.floorDiv(146_097L)
            val doe = z - era * 146_097
            val yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365
            val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
            val mp = (5 * doy + 2) / 153
            val day = (doy - (153 * mp + 2) / 5 + 1).toInt()
            val month = (if (mp < 10) mp + 3 else mp - 9).toInt()
            val year = (yoe + era * 400 + if (month <= 2) 1 else 0).toInt()
            val h = (sod / 3600).toInt()
            val m = ((sod % 3600) / 60).toInt()
            val s = (sod % 60).toInt()
            val time = (h shl 11) or (m shl 5) or (s / 2)
            val date = ((year - 1980).coerceIn(0, 127) shl 9) or (month shl 5) or day
            return time to date
        }
    }
}

/** CRC-32 (IEEE 802.3, the one ZIP uses). */
class Crc32 {
    private var crc = -1

    val value: Int get() = crc.inv()

    fun update(buf: ByteArray, off: Int = 0, len: Int = buf.size) {
        var c = crc
        for (i in off until off + len) c = TABLE[(c xor buf[i].toInt()) and 0xFF] xor (c ushr 8)
        crc = c
    }

    companion object {
        private val TABLE = IntArray(256) { n ->
            var c = n
            repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor 0xEDB88320.toInt() else c ushr 1 }
            c
        }
    }
}
