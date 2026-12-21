package io.github.ealang.agentrelay.dump

import java.io.ByteArrayOutputStream
import io.github.ealang.agentrelay.server.WatchRecording
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecordingDumpsTest {
    @get:Rule val temp = TemporaryFolder()
    private val cache by lazy { File(temp.root, "cache") }
    private var id: String? = "enabled"
    private val pending = mutableListOf<Runnable>()
    private val saved = mutableListOf<Triple<String, String, ByteArray>>()
    private val log = mutableListOf<String>()
    private val dumps by lazy {
        RecordingDumps(cache, { id }, Executor { pending.add(it) }, { sample ->
            val bytes = ByteArrayOutputStream().also(sample::writeAudio).toByteArray()
            saved += Triple(sample.name, sample.text, bytes)
        }, log::add)
    }

    @Test
    fun `watch WAV wraps the untouched frames with a standard PCM16 header`() {
        val pcm = ByteArray(32000) { (it * 71).toByte() }
        WatchRecording(temp.root).use { live ->
            pcm.asList().chunked(3201).forEach { live.append(it.toByteArray()) }
            dumps.watch(id, 1500, live.seal()!!, "café", live = true)
        }
        pending.single().run()
        val (name, text, audio) = saved.single()
        assertEquals("1500_pebble_openai-live", name)
        assertEquals("café", text)
        val wav = ByteBuffer.wrap(audio).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(audio, 0, 4))
        assertEquals(32036, wav.getInt(4))
        assertEquals("WAVEfmt ", String(audio, 8, 8))
        assertEquals(1, wav.getShort(20).toInt())
        assertEquals(1, wav.getShort(22).toInt())
        assertEquals(16000, wav.getInt(24))
        assertEquals(32000, wav.getInt(28))
        assertEquals(16, wav.getShort(34).toInt())
        assertEquals("data", String(audio, 36, 4))
        assertEquals(32000, wav.getInt(40))
        assertArrayEquals(pcm, audio.copyOfRange(44, audio.size))
        assertTrue(cache.list()!!.isEmpty())
    }

    @Test
    fun `Index copy survives the upload being deleted before background export`() {
        val original = ByteArray(27000) { (it * 101).toByte() }
        val upload = temp.newFile().apply { writeBytes(original) }
        dumps.index(id, 1700, upload, "text", supplied = true)
        upload.delete()
        pending.single().run()
        assertArrayEquals(original, saved.single().third)
        assertEquals("1700_index_pebble", saved.single().first)
        assertTrue(cache.list()!!.isEmpty())
    }

    @Test
    fun `off by default and enabling later never captures a previously admitted item`() {
        id = null
        assertNull(dumps.activeSession())
        id = "later"
        dumps.index(null, 1, temp.newFile().apply { writeText("original") }, "later", false)
        assertTrue(pending.isEmpty())
        assertTrue(!cache.exists())
    }

    @Test
    fun `cancelling silence and changing the destination discard private copies`() {
        val audio = temp.newFile().apply { writeText("sample") }
        dumps.watch(id, 1, audio, " ", live = true)
        val original = id
        id = "another"
        dumps.watch(original, 1, audio, "not exported", live = false)
        dumps.watch(id, 1, audio, "also not exported", live = true)
        id = null
        pending.single().run()
        assertTrue(saved.isEmpty())
        assertTrue(cache.list()!!.isEmpty())
    }

    @Test
    fun `a failed output provider leaves no cache and does not reveal its error or text`() {
        val collector = RecordingDumps(cache, { id }, Executor { it.run() }, { error("private") }, log::add)
        collector.index(id, 1, temp.newFile().apply { writeText("audio") }, "private", false)
        assertTrue(cache.list()!!.isEmpty())
        assertTrue(log.single().contains("failed"))
        assertTrue("private" !in log.single())
    }
}
