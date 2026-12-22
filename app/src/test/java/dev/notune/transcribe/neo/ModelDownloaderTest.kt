package dev.notune.transcribe.neo

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.UnknownHostException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Collections
import java.util.Random

/** The voice model download with a fake site (no network): Range, redirects, checks, cancel, messages. */
class ModelDownloaderTest {

    private lateinit var dir: File
    private val data = ByteArray(600_000).also {
        Random(7).nextBytes(it)
        "GGUF".toByteArray().copyInto(it)
    }
    private val sha = ModelDownloader.hex(MessageDigest.getInstance("SHA-256").digest(data))
    private val states: MutableList<DownloadState> = Collections.synchronizedList(mutableListOf())

    private class FakeReply(override val code: Int, private val headers: Map<String, String>, override val body: InputStream) : Reply {
        var closed = false
        override fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, true) }?.value
        override fun close() {
            closed = true
        }
    }

    /** A body that sends [bytes] and then breaks (a dropped connection) instead of ending normally. */
    private class Breaking(bytes: ByteArray) : InputStream() {
        private val src = ByteArrayInputStream(bytes)
        override fun read(): Int = src.read().let { if (it < 0) throw IOException("reset") else it }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = src.read(b, off, len)
            if (n < 0) throw IOException("reset")
            return n
        }
    }

    /** huggingface.co answers 302 to the CDN, which serves [content] (honoring Range unless [ignoreRange]). */
    private inner class Site(var content: ByteArray = data) : Transport {
        val calls: MutableList<Pair<String, Long>> = Collections.synchronizedList(mutableListOf())
        var ignoreRange = false
        var breakAfter = -1
        var status = 0
        var answer416Once = false

        override fun get(url: String, from: Long): Reply {
            calls.add(url to from)
            if (url.startsWith(START)) return FakeReply(302, mapOf("Location" to "https://cdn.example/m.gguf?sig=1"), ByteArrayInputStream(ByteArray(0)))
            if (status != 0) return FakeReply(status, emptyMap(), ByteArrayInputStream(ByteArray(0)))
            if (answer416Once && from > 0) {
                answer416Once = false
                return FakeReply(416, emptyMap(), ByteArrayInputStream(ByteArray(0)))
            }
            val start = if (ignoreRange) 0 else from.toInt()
            var bytes = content.copyOfRange(start, content.size)
            val body: InputStream = if (breakAfter >= 0) {
                bytes = bytes.copyOf(minOf(breakAfter, bytes.size))
                Breaking(bytes)
            } else {
                ByteArrayInputStream(bytes)
            }
            return if (start > 0) {
                FakeReply(206, mapOf("Content-Range" to "bytes $start-${content.size - 1}/${content.size}"), body)
            } else {
                FakeReply(200, emptyMap(), body)
            }
        }
    }

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("modelos").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun downloader(
        t: Transport,
        free: Long = Long.MAX_VALUE,
        cancelled: () -> Boolean = { false },
        url: String = START,
    ) = ModelDownloader(dir, NAME, data.size.toLong(), sha, url, t, { free }, cancelled, { states.add(it) })

    private val part get() = File(dir, "$NAME.part")
    private val dest get() = File(dir, NAME)

    @Test
    fun downloadsFollowsTheRedirectAndChecks() {
        val site = Site()
        val r = downloader(site).run()
        assertEquals(ModelDownloader.CARGANDO, r.state)
        assertArrayEquals(data, dest.readBytes())
        assertFalse(part.exists())
        assertEquals(listOf(START to 0L, "https://cdn.example/m.gguf?sig=1" to 0L), site.calls)
        assertTrue(states.any { it.state == ModelDownloader.DESCARGANDO && it.done == data.size.toLong() })
        assertEquals(ModelDownloader.VERIFICANDO, states.last().state)
    }

    @Test
    fun continuesAPartialFileWithRangeOnEveryHop() {
        part.writeBytes(data.copyOf(250_000))
        val site = Site()
        val r = downloader(site).run()
        assertEquals(ModelDownloader.CARGANDO, r.state)
        assertArrayEquals(data, dest.readBytes())
        assertEquals(listOf(250_000L, 250_000L), site.calls.map { it.second })
        assertEquals(250_000L, states.first().done)
    }

    @Test
    fun aSiteThatIgnoresRangeStartsOver() {
        part.writeBytes(data.copyOf(100_000))
        val site = Site().apply { ignoreRange = true }
        assertEquals(ModelDownloader.CARGANDO, downloader(site).run().state)
        assertArrayEquals(data, dest.readBytes())
    }

    @Test
    fun range416StartsOverOnce() {
        part.writeBytes(data.copyOf(100_000))
        val site = Site().apply { answer416Once = true }
        assertEquals(ModelDownloader.CARGANDO, downloader(site).run().state)
        assertArrayEquals(data, dest.readBytes())
        assertEquals(0L, site.calls.last().second)
    }

    @Test
    fun aCutKeepsThePartAndContinueFinishesIt() {
        val site = Site().apply { breakAfter = 200_000 }
        val r = downloader(site).run()
        assertEquals(ModelDownloader.ERROR, r.state)
        assertEquals(ModelDownloader.MSG_CORTADA, r.msg)
        assertEquals(200_000L, part.length())
        assertEquals(200_000L, r.done)
        assertFalse(dest.exists())

        site.breakAfter = -1
        site.calls.clear()
        assertEquals(ModelDownloader.CARGANDO, downloader(site).run().state)
        assertEquals(200_000L, site.calls.last().second)
        assertArrayEquals(data, dest.readBytes())
    }

    @Test
    fun aBodyThatEndsEarlyIsACutToo() {
        val site = Site(data.copyOf(400_000))
        val r = downloader(site).run()
        assertEquals(ModelDownloader.MSG_CORTADA, r.msg)
        assertEquals(400_000L, part.length())
    }

    @Test
    fun aDamagedFileIsDeleted() {
        val bad = data.copyOf().also { it[500_000] = (it[500_000] + 1).toByte() }
        val r = downloader(Site(bad)).run()
        assertEquals(ModelDownloader.ERROR, r.state)
        assertEquals(ModelDownloader.MSG_DANADO, r.msg)
        assertFalse(part.exists())
        assertFalse(dest.exists())
    }

    @Test
    fun aFileThatIsNotGgufIsRefusedEvenWithTheRightHash() {
        val notGguf = data.copyOf().also { it[0] = 'X'.code.toByte() }
        val d = ModelDownloader(dir, NAME, notGguf.size.toLong(), ModelDownloader.hex(MessageDigest.getInstance("SHA-256").digest(notGguf)),
            START, Site(notGguf), { Long.MAX_VALUE }, { false }, { })
        assertEquals(ModelDownloader.MSG_DANADO, d.run().msg)
        assertFalse(part.exists())
    }

    @Test
    fun aTooLongBodyIsDamaged() {
        val r = downloader(Site(data + ByteArray(10))).run()
        assertEquals(ModelDownloader.MSG_DANADO, r.msg)
        assertFalse(part.exists())
    }

    @Test
    fun noSpaceStopsBeforeTheNetwork() {
        val site = Site()
        val r = downloader(site, free = data.size + ModelDownloader.FREE_SPACE_MARGIN - 1).run()
        assertEquals(ModelDownloader.MSG_ESPACIO, r.msg)
        assertTrue(site.calls.isEmpty())
        // What is already downloaded does not need space again.
        part.writeBytes(data.copyOf(1000))
        assertEquals(ModelDownloader.CARGANDO, downloader(Site(), free = data.size + ModelDownloader.FREE_SPACE_MARGIN - 1000).run().state)
    }

    @Test
    fun redirectsAreHttpsOnlyAndLimited() {
        val toHttp = Transport { _, _ -> FakeReply(302, mapOf("Location" to "http://cdn.example/m.gguf"), ByteArrayInputStream(ByteArray(0))) }
        assertEquals(ModelDownloader.MSG_SITIO, downloader(toHttp).run().msg)

        var hops = 0
        val loop = Transport { _, _ ->
            hops++
            FakeReply(302, mapOf("Location" to "/next/$hops"), ByteArrayInputStream(ByteArray(0)))
        }
        assertEquals(ModelDownloader.MSG_SITIO, downloader(loop).run().msg)
        assertEquals(ModelDownloader.MAX_REDIRECTS + 1, hops)

        // Five redirects (relative ones too) are fine.
        val five = Site()
        var n = 0
        val chain = Transport { url, from ->
            if (n < 5) {
                n++
                FakeReply(307, mapOf("Location" to "/hop$n"), ByteArrayInputStream(ByteArray(0)))
            } else {
                assertEquals("https://huggingface.example/hop5", url)
                five.get("https://cdn.example/x", from)
            }
        }
        assertEquals(ModelDownloader.CARGANDO, downloader(chain).run().state)
        assertEquals(ModelDownloader.MSG_SITIO, downloader(Site(), url = "http://huggingface.example/m.gguf").run().msg)
    }

    @Test
    fun siteErrorsAndNoInternet() {
        assertEquals(ModelDownloader.MSG_SITIO, downloader(Site().apply { status = 503 }).run().msg)
        assertEquals(ModelDownloader.MSG_SITIO, downloader(Site().apply { status = 404 }).run().msg)
        val offline = Transport { _, _ -> throw UnknownHostException("huggingface.co") }
        val r = downloader(offline).run()
        assertEquals(ModelDownloader.ERROR, r.state)
        assertEquals(ModelDownloader.MSG_SIN_INTERNET, r.msg)
        // Messages never carry the URL or an exception text.
        for (m in listOf(ModelDownloader.MSG_SITIO, ModelDownloader.MSG_SIN_INTERNET, ModelDownloader.MSG_CORTADA)) {
            assertFalse(m.contains("http") || m.contains("Exception"))
        }
    }

    @Test
    fun cancelKeepsThePartAndDiscardStartsOver() {
        var cancel = false
        val d = ModelDownloader(dir, NAME, data.size.toLong(), sha, START, Site(), { Long.MAX_VALUE }, { cancel }) {
            if (it.done >= 256 * 1024) cancel = true
        }
        val r = d.run()
        assertEquals(ModelDownloader.CANCELADO, r.state)
        assertTrue(part.length() > 0)
        assertFalse(dest.exists())

        val site = Site()
        assertEquals(ModelDownloader.CARGANDO, downloader(site).run(discard = true).state)
        assertEquals(0L, site.calls.first().second)
        assertArrayEquals(data, dest.readBytes())
    }

    @Test
    fun aCompletePartIsOnlyCheckedAndAnOldModelReplaced() {
        part.writeBytes(data)
        dest.writeBytes(byteArrayOf(1, 2, 3))
        val site = Site()
        assertEquals(ModelDownloader.CARGANDO, downloader(site).run().state)
        assertTrue(site.calls.isEmpty())
        assertArrayEquals(data, dest.readBytes())
    }

    @Test
    fun helpers() {
        assertEquals(100L, ModelDownloader.rangeStart("bytes 100-599/600"))
        assertEquals(0L, ModelDownloader.rangeStart("bytes 0-9/*"))
        assertNull(ModelDownloader.rangeStart(null))
        assertNull(ModelDownloader.rangeStart("bytes */600"))
        assertTrue(ModelDownloader.isHttps("https://huggingface.co/x"))
        assertTrue(ModelDownloader.isHttps("HTTPS://cdn.example/x?a=1"))
        assertFalse(ModelDownloader.isHttps("http://huggingface.co/x"))
        assertFalse(ModelDownloader.isHttps("file:///etc/passwd"))
        assertFalse(ModelDownloader.isHttps("https:///nohost"))
        assertNull(ModelDownloader.networkDecision(connected = true, metered = false, allowMobile = false))
        assertEquals(ModelDownloader.DATOS, ModelDownloader.networkDecision(connected = true, metered = true, allowMobile = false))
        assertNull(ModelDownloader.networkDecision(connected = true, metered = true, allowMobile = true))
        assertEquals(ModelDownloader.SIN_RED, ModelDownloader.networkDecision(connected = false, metered = false, allowMobile = true))
    }

    @Test
    fun hubThrottlesProgressAndRemembersTheEnd() {
        var now = 1_000L
        val hub = DownloadHub { now }
        val seen = mutableListOf<DownloadState>()
        hub.addListener { seen.add(it) }
        assertNull(hub.status())
        assertFalse(hub.cancel())

        assertTrue(hub.begin(0, 100))
        assertFalse(hub.begin(0, 100))
        assertTrue(hub.isRunning)
        for (i in 1..50) {
            now += 10 // 50 updates in half a second
            hub.publish(DownloadState(ModelDownloader.DESCARGANDO, i.toLong(), 100))
        }
        val progress = seen.count { it.state == ModelDownloader.DESCARGANDO }
        assertTrue("sent $progress", progress in 2..3)
        assertEquals(50L, hub.status()!!.getLong("done"))
        hub.publish(DownloadState(ModelDownloader.VERIFICANDO, 100, 100)) // a new step always goes out
        assertEquals(ModelDownloader.VERIFICANDO, seen.last().state)

        assertTrue(hub.cancel())
        assertTrue(hub.isCancelled)
        hub.end(DownloadState(ModelDownloader.CANCELADO, 60, 100))
        assertFalse(hub.isRunning)
        assertEquals(ModelDownloader.CANCELADO, seen.last().state)
        assertEquals("cancelado", hub.status()!!.getString("state"))

        assertTrue(hub.begin(60, 100))
        assertFalse(hub.isCancelled)
        hub.end(DownloadState(ModelDownloader.ERROR, 70, 100, ModelDownloader.MSG_CORTADA))
        val st = hub.status()!!
        assertEquals("error", st.getString("state"))
        assertEquals(ModelDownloader.MSG_CORTADA, st.getString("msg"))
        assertEquals(70L, st.getLong("done"))
        assertEquals(100L, st.getLong("total"))

        assertTrue(hub.begin(0, 100))
        hub.end(DownloadState(ModelDownloader.LISTO, 100, 100))
        assertNull(hub.status())
        assertEquals(ModelDownloader.LISTO, seen.last().state)
        assertNotNull(hub.last)
    }

    @Test
    fun continueRightAfterCancelStartsAgainInsteadOfBeingLost() {
        val hub = DownloadHub { 0L }
        val seen = mutableListOf<DownloadState>()
        hub.addListener { seen.add(it) }
        assertFalse(hub.queueRestart(false)) // nothing running

        assertTrue(hub.begin(0, 100))
        assertFalse(hub.queueRestart(false)) // running and not cancelled: nothing to queue
        assertTrue(hub.cancel())
        assertTrue(hub.queueRestart(false)) // «Continuar» while the cancelled run is still stopping
        assertTrue(hub.queueRestart(true)) // «Empezar de nuevo» on top of it wins

        var ended = false
        val again = hub.finish(DownloadState(ModelDownloader.CANCELADO, 40, 100)) { ended = true }
        assertEquals(true, again)
        assertFalse(ended)
        assertTrue(hub.isRunning)
        assertFalse(hub.isCancelled)
        assertTrue(seen.none { it.state == ModelDownloader.CANCELADO }) // the page never sees "cancelado"

        // No restart queued: the run ends as before.
        assertNull(hub.finish(DownloadState(ModelDownloader.ERROR, 50, 100, ModelDownloader.MSG_CORTADA)) { ended = true })
        assertTrue(ended)
        assertFalse(hub.isRunning)
        assertEquals(ModelDownloader.ERROR, seen.last().state)
    }

    @Test
    fun cancelAgainDropsTheQueuedRestartAndAFinishedModelIsNotDownloadedAgain() {
        val hub = DownloadHub { 0L }
        assertTrue(hub.begin(0, 100))
        assertTrue(hub.cancel())
        assertTrue(hub.queueRestart(false))
        assertTrue(hub.cancel()) // cancelled again: the restart is dropped
        assertNull(hub.finish(DownloadState(ModelDownloader.CANCELADO, 10, 100)))
        assertFalse(hub.isRunning)

        assertTrue(hub.begin(0, 100))
        assertTrue(hub.cancel())
        assertTrue(hub.queueRestart(false))
        // The model finished anyway: no second download.
        assertNull(hub.finish(DownloadState(ModelDownloader.LISTO, 100, 100)))
        assertFalse(hub.isRunning)
        assertEquals(ModelDownloader.LISTO, hub.last!!.state)
    }

    @Test
    fun listoWaitsForTheEngine() {
        val g = LoadGate()
        val cargando = DownloadState(ModelDownloader.CARGANDO, 100, 100)
        val listo = DownloadState(ModelDownloader.LISTO, 100, 100)
        // No reload going on: everything passes.
        assertEquals(listo, g.pass(listo))
        assertNull(g.loaded(null))

        g.loading()
        assertEquals(cargando, g.pass(cargando))
        assertNull(g.pass(listo)) // held back while the engine loads
        assertEquals(ModelDownloader.LISTO, g.loaded(null)!!.state)
        assertNull(g.loaded(null)) // only once

        g.loading()
        assertNull(g.pass(listo))
        val err = g.loaded("no cargó")!!
        assertEquals(ModelDownloader.ERROR, err.state)
        assertEquals("no cargó", err.msg)

        // The engine answered before "listo" arrived.
        g.loading()
        assertNull(g.loaded("falló"))
        assertEquals(ModelDownloader.ERROR, g.pass(listo)!!.state)
        assertEquals(listo, g.pass(listo)) // later downloads are not changed
        val prog = DownloadState(ModelDownloader.DESCARGANDO, 5, 100)
        g.loading()
        assertEquals(prog, g.pass(prog))
    }

    @Test
    fun leftoverPartialFiles() {
        val now = 100_000_000L
        val old = now - ModelDownloader.STALE_PART_MS
        val fresh = now - 1_000
        val part = "$NAME.part"
        val files = listOf(
            Pair(part, old),
            Pair("otro (1).gguf.part", old),
            Pair("importando.gguf.part", fresh),
            Pair(NAME, old),
            Pair("x.gguf", old),
        )
        assertEquals(listOf("otro (1).gguf.part"), ModelDownloader.partialsToDelete(files, part, now, dropDownloadPart = false))
        assertEquals(listOf(part, "otro (1).gguf.part"), ModelDownloader.partialsToDelete(files, part, now, dropDownloadPart = true))
        // The download's own partial file is kept however old it is, while no model is in use.
        assertTrue(ModelDownloader.partialsToDelete(listOf(Pair(part, 0L)), part, now, false).isEmpty())
    }

    companion object {
        private const val NAME = "parakeet-ultra-Q4_K_M.gguf"
        private const val START = "https://huggingface.example/m.gguf"
    }
}
