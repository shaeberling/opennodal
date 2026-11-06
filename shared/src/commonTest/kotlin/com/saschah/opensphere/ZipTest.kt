package com.saschah.opensphere

import com.saschah.opensphere.session.Crc32
import com.saschah.opensphere.session.ZipWriter
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertContentEquals

class ZipTest {
    @Test
    fun crc32_matches_the_check_value() {
        val c = Crc32()
        c.update("123456789".encodeToByteArray())
        assertEquals(0xCBF43926.toInt(), c.value)
    }

    @Test
    fun dos_time_of_a_known_instant() {
        // 2026-11-06T09:21:39Z
        val (time, date) = ZipWriter.dosTime(1_793_956_899_000L)
        assertEquals((9 shl 11) or (21 shl 5) or (39 / 2), time)
        assertEquals(((2026 - 1980) shl 9) or (11 shl 5) or 6, date)
    }

    @Test
    fun writes_entries_a_reader_can_walk() {
        val fs = FakeFileSystem()
        val big = ByteArray(700_000) { (it * 31 + it / 7).toByte() }
        fs.createDirectories("/src".toPath())
        fs.write("/src/frame.jpg".toPath()) { write(big) }
        ZipWriter(fs, "/out.zip".toPath()).use { zip ->
            zip.addText("s/session.json", "{\"id\":\"x\"}")
            zip.addFile("s/frames/0001.jpg", "/src/frame.jpg".toPath())
            zip.addBytes("s/empty.txt", ByteArray(0))
        }
        val zip = fs.read("/out.zip".toPath()) { readByteArray() }

        fun u16(at: Int) = (zip[at].toInt() and 0xFF) or ((zip[at + 1].toInt() and 0xFF) shl 8)
        fun u32(at: Int) = u16(at) or (u16(at + 2) shl 16)

        // End of central directory, then each central entry, then its local header and data.
        val end = zip.size - 22
        assertEquals(0x06054b50, u32(end))
        assertEquals(3, u16(end + 10))
        var cd = u32(end + 16)
        val names = ArrayList<String>()
        repeat(3) {
            assertEquals(0x02014b50, u32(cd))
            val crc = u32(cd + 16)
            val size = u32(cd + 24)
            val nameLen = u16(cd + 28)
            val local = u32(cd + 42)
            val name = zip.copyOfRange(cd + 46, cd + 46 + nameLen).decodeToString()
            names += name
            assertEquals(0x04034b50, u32(local))
            assertEquals(0, u16(local + 8), "stored")
            assertEquals(crc, u32(local + 14))
            assertEquals(size, u32(local + 22))
            val dataAt = local + 30 + u16(local + 26) + u16(local + 28)
            val data = zip.copyOfRange(dataAt, dataAt + size)
            assertEquals(crc, Crc32().apply { update(data) }.value)
            if (name.endsWith(".jpg")) assertContentEquals(big, data)
            cd += 46 + nameLen
        }
        assertEquals(listOf("s/session.json", "s/frames/0001.jpg", "s/empty.txt"), names)
    }
}
