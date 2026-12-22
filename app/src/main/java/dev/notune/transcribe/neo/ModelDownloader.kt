package dev.notune.transcribe.neo

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.URI
import java.net.URL
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

/** One step of the voice model download, as the page sees it (event "model_progress"). */
class DownloadState(val state: String, val done: Long, val total: Long, val msg: String? = null) {
    val terminal: Boolean get() = state == ModelDownloader.LISTO || state == ModelDownloader.ERROR || state == ModelDownloader.CANCELADO

    fun toJson(): JSONObject {
        val o = JSONObject().put("state", state).put("done", done).put("total", total)
        if (msg != null) o.put("msg", msg)
        return o
    }
}

/** One GET answer; [close] also aborts a body that is still being read. */
interface Reply : Closeable {
    val code: Int
    fun header(name: String): String?
    val body: InputStream
}

/** The network for the download. Tests use a fake; the app uses [HttpsTransport]. */
fun interface Transport {
    /** One GET that does NOT follow redirects. [from] > 0 asks for the bytes from there on (Range). */
    fun get(url: String, from: Long): Reply
}

/**
 * Plain HTTPS with the system's certificates (the model host is a public site: none of the clinic PC's
 * certificate pinning applies here). Redirects are followed by [ModelDownloader] itself, so the Range
 * header is sent again on every hop and only HTTPS is ever used.
 */
class HttpsTransport(private val connectMs: Int = 15_000, private val readMs: Int = 30_000) : Transport {
    override fun get(url: String, from: Long): Reply {
        val u = URL(url)
        if (u.protocol != "https") throw IOException("not https")
        val c = u.openConnection() as HttpsURLConnection
        c.instanceFollowRedirects = false
        c.connectTimeout = connectMs
        c.readTimeout = readMs
        c.useCaches = false
        c.setRequestProperty("Accept-Encoding", "identity")
        if (from > 0) c.setRequestProperty("Range", "bytes=$from-")
        val status = try {
            c.responseCode
        } catch (e: IOException) {
            c.disconnect()
            throw e
        }
        return object : Reply {
            override val code = status
            override fun header(name: String): String? = c.getHeaderField(name)
            override val body: InputStream by lazy {
                if (status >= HttpURLConnection.HTTP_BAD_REQUEST) c.errorStream ?: ByteArrayInputStream(ByteArray(0)) else c.inputStream
            }
            override fun close() = c.disconnect()
        }
    }
}

/**
 * Downloads the voice model into [dir]/<file>.part (continuing a partial file with Range), checks size,
 * the "GGUF" start and the SHA-256, then renames it to [dir]/<file>. Plain JVM code (no Android), run on
 * its own thread by ModelDownloadService. Errors come back as a state with a short Spanish message; the
 * partial file is kept unless it is damaged, so «Continuar» goes on from where it stopped.
 */
class ModelDownloader(
    private val dir: File,
    private val fileName: String,
    private val totalBytes: Long,
    private val sha256: String,
    private val url: String,
    private val transport: Transport,
    private val freeSpace: () -> Long,
    private val isCancelled: () -> Boolean,
    private val progress: (DownloadState) -> Unit,
) {
    val part: File get() = File(dir, "$fileName.part")
    val dest: File get() = File(dir, fileName)

    @Volatile private var open: Reply? = null

    private class Stop(val state: DownloadState, val deletePart: Boolean) : Exception()

    /** Closes the connection being read, so a cancel does not wait for the read timeout. */
    fun abort() {
        try {
            open?.close()
        } catch (e: Exception) {
            // ignore
        }
    }

    /**
     * Runs the whole download. Returns state [CARGANDO] when the checked model is in place (the caller
     * selects and loads it), or an [ERROR] / [CANCELADO] state. [discard] deletes a partial file first.
     */
    fun run(discard: Boolean = false): DownloadState = try {
        dir.mkdirs()
        if (discard) part.delete()
        download()
    } catch (s: Stop) {
        if (s.deletePart) part.delete()
        s.state
    } catch (e: IOException) {
        // The connection dropped while reading (or the file could not be written): keep what arrived.
        val done = part.length()
        if (isCancelled()) DownloadState(CANCELADO, done, totalBytes) else DownloadState(ERROR, done, totalBytes, MSG_CORTADA)
    } catch (e: Exception) {
        DownloadState(ERROR, part.length(), totalBytes, MSG_SITIO)
    }

    private fun download(): DownloadState {
        var restarts = 0
        // At most one start-over (a 416 or a part that does not fit): a second one is the site's fault.
        for (attempt in 0..2) {
            var have = if (part.exists()) part.length() else 0L
            checkCancel(have)
            if (have > totalBytes) {
                part.delete()
                have = 0L
            }
            if (freeSpace() < totalBytes - have + FREE_SPACE_MARGIN) throw fail(MSG_ESPACIO, have, deletePart = false)
            val md = MessageDigest.getInstance("SHA-256")
            if (have > 0) hashFile(md, have)
            progress(DownloadState(DESCARGANDO, have, totalBytes))
            if (have < totalBytes) {
                val r = fetch(have)
                try {
                    var append = false
                    when (r.code) {
                        HTTP_RANGE_NOT_SATISFIABLE -> {
                            if (restarts++ >= 1) throw fail(MSG_SITIO, have, deletePart = false)
                            part.delete()
                            continue
                        }
                        HttpURLConnection.HTTP_PARTIAL -> {
                            if ((rangeStart(r.header("Content-Range")) ?: have) != have) {
                                // Not the part we asked for: start over once.
                                if (restarts++ >= 1) throw fail(MSG_SITIO, have, deletePart = false)
                                part.delete()
                                continue
                            }
                            append = have > 0
                        }
                        HttpURLConnection.HTTP_OK -> {
                            // The site sent the whole file: the partial file starts over.
                            have = 0L
                            md.reset()
                        }
                        else -> throw fail(MSG_SITIO, have, deletePart = false)
                    }
                    have = stream(r.body, append, have, md)
                } finally {
                    open = null
                    try {
                        r.close()
                    } catch (e: Exception) {
                        // ignore
                    }
                }
            }
            // The body ended before the end of the file: keep it, «Continuar» goes on from here.
            if (have < totalBytes) throw fail(MSG_CORTADA, have, deletePart = false)
            return verify(md)
        }
        throw fail(MSG_SITIO, part.length(), deletePart = false)
    }

    private fun fail(msg: String, done: Long, deletePart: Boolean) = Stop(DownloadState(ERROR, done, totalBytes, msg), deletePart)

    private fun checkCancel(done: Long) {
        if (isCancelled()) throw Stop(DownloadState(CANCELADO, done, totalBytes), deletePart = false)
    }

    /** GET following at most [MAX_REDIRECTS] redirects, HTTPS only, asking again for the same Range each hop. */
    private fun fetch(from: Long): Reply {
        var u = url
        for (hop in 0..MAX_REDIRECTS) {
            if (!isHttps(u)) throw fail(MSG_SITIO, from, deletePart = false)
            checkCancel(from)
            val r = try {
                transport.get(u, from)
            } catch (e: UnknownHostException) {
                throw fail(MSG_SIN_INTERNET, from, deletePart = false)
            } catch (e: ConnectException) {
                throw fail(MSG_SIN_INTERNET, from, deletePart = false)
            } catch (e: NoRouteToHostException) {
                throw fail(MSG_SIN_INTERNET, from, deletePart = false)
            } catch (e: IOException) {
                if (isCancelled()) throw Stop(DownloadState(CANCELADO, from, totalBytes), deletePart = false)
                throw fail(MSG_SITIO, from, deletePart = false)
            }
            open = r
            if (r.code !in REDIRECTS) return r
            val loc = r.header("Location")
            open = null
            try {
                r.close()
            } catch (e: Exception) {
                // ignore
            }
            if (loc.isNullOrBlank() || hop == MAX_REDIRECTS) throw fail(MSG_SITIO, from, deletePart = false)
            u = try {
                URI(u).resolve(loc.trim()).toString()
            } catch (e: Exception) {
                throw fail(MSG_SITIO, from, deletePart = false)
            }
        }
        throw fail(MSG_SITIO, from, deletePart = false)
    }

    private fun stream(body: InputStream, append: Boolean, start: Long, md: MessageDigest): Long {
        var have = start
        FileOutputStream(part, append).use { out ->
            val buf = ByteArray(BUFFER)
            while (true) {
                checkCancel(have)
                val n = body.read(buf)
                if (n < 0) break
                if (have + n > totalBytes) throw fail(MSG_DANADO, have, deletePart = true)
                out.write(buf, 0, n)
                md.update(buf, 0, n)
                have += n
                progress(DownloadState(DESCARGANDO, have, totalBytes))
            }
        }
        return have
    }

    /** Hashes the first [len] bytes already in the partial file (about a second per 500 MB). */
    private fun hashFile(md: MessageDigest, len: Long) {
        FileInputStream(part).use { input ->
            val buf = ByteArray(BUFFER)
            var left = len
            while (left > 0) {
                checkCancel(len)
                val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) break
                md.update(buf, 0, n)
                left -= n
            }
        }
    }

    private fun verify(md: MessageDigest): DownloadState {
        progress(DownloadState(VERIFICANDO, totalBytes, totalBytes))
        val f = part
        if (f.length() != totalBytes || !startsWithGguf(f)) throw fail(MSG_DANADO, 0, deletePart = true)
        if (!hex(md.digest()).equals(sha256, ignoreCase = true)) throw fail(MSG_DANADO, 0, deletePart = true)
        val d = dest
        if (d.exists() && !d.delete()) throw fail(MSG_GUARDAR, totalBytes, deletePart = false)
        if (!f.renameTo(d)) throw fail(MSG_GUARDAR, totalBytes, deletePart = false)
        return DownloadState(CARGANDO, totalBytes, totalBytes)
    }

    companion object {
        const val DESCARGANDO = "descargando"
        const val VERIFICANDO = "verificando"
        const val CARGANDO = "cargando"
        const val LISTO = "listo"
        const val ERROR = "error"
        const val CANCELADO = "cancelado"
        /** Reply to "modelDownload" on mobile data: the page asks and calls again with allowMobile. */
        const val DATOS = "datos"
        const val SIN_RED = "sin_red"

        const val MSG_SIN_INTERNET = "No hay internet. Conecta el teléfono al wifi y toca «Descargar» otra vez."
        const val MSG_CORTADA = "Se cortó la descarga. Toca «Continuar»: sigue desde donde se quedó."
        const val MSG_ESPACIO = "No hay espacio en el teléfono. Libera unos 600 MB y vuelve a intentar."
        const val MSG_DANADO = "El archivo bajó incompleto o dañado. Toca «Descargar» para empezar otra vez."
        const val MSG_SITIO = "El sitio del modelo no responde ahora. Intenta más tarde."
        const val MSG_GUARDAR = "No se pudo guardar el modelo en el teléfono. Toca «Descargar» otra vez."
        const val MSG_DATOS = "Estás con datos del celular. El modelo pesa 486 MB. ¿Descargar de todos modos?"
        const val MSG_NO_EMPIEZA = "No se pudo empezar la descarga. Vuelve a intentar."

        /** Keep this much free space beyond the model file itself (same as ModelsActivity). */
        const val FREE_SPACE_MARGIN = 64L * 1024 * 1024
        const val MAX_REDIRECTS = 5
        private const val HTTP_RANGE_NOT_SATISFIABLE = 416
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)
        private const val BUFFER = 256 * 1024

        /** The one download of the app, shared by the service and any screen showing it. */
        @JvmField val hub = DownloadHub()

        /** Whether "modelDownload" may start: null = go, [SIN_RED] = no internet, [DATOS] = ask first. */
        @JvmStatic
        fun networkDecision(connected: Boolean, metered: Boolean, allowMobile: Boolean): String? = when {
            !connected -> SIN_RED
            metered && !allowMobile -> DATOS
            else -> null
        }

        fun isHttps(url: String): Boolean = try {
            val u = URI(url)
            u.scheme?.lowercase(Locale.ROOT) == "https" && !u.host.isNullOrEmpty()
        } catch (e: Exception) {
            false
        }

        /** Start of "bytes <start>-<end>/<size>", or null if the header is missing or odd. */
        fun rangeStart(contentRange: String?): Long? {
            val m = Regex("bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)").find(contentRange ?: return null) ?: return null
            return m.groupValues[1].toLongOrNull()
        }

        fun startsWithGguf(f: File): Boolean = try {
            FileInputStream(f).use { input ->
                val b = ByteArray(4)
                input.read(b) == 4 && b[0] == 'G'.code.toByte() && b[1] == 'G'.code.toByte() &&
                    b[2] == 'U'.code.toByte() && b[3] == 'F'.code.toByte()
            }
        } catch (e: IOException) {
            false
        }

        fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

        /** A partial file not written for this long is left over from a download or import that died. */
        const val STALE_PART_MS = 10L * 60 * 1000

        /**
         * Which "*.part" files in the models folder can go: [files] is (name, lastModified). Partial imports
         * (any name but [downloadPart]) go once nothing wrote them for [STALE_PART_MS]; the download's own
         * partial file goes only when [dropDownloadPart] (a model is in use and nothing is downloading).
         */
        @JvmStatic
        fun partialsToDelete(files: List<Pair<String, Long>>, downloadPart: String, now: Long, dropDownloadPart: Boolean): List<String> =
            files.filter { (name, modified) ->
                name.endsWith(".part") &&
                    (if (name == downloadPart) dropDownloadPart else now - modified >= STALE_PART_MS)
            }.map { it.first }
    }
}

/**
 * Holds back the last "listo" of a download until the voice engine says it loaded the new model, so the
 * page does not say "listo" while the model is still loading. A failed load turns it into an "error".
 */
class LoadGate {
    private var waiting = false
    private var held: DownloadState? = null
    private var answered = false
    private var failure: String? = null

    /** The model is in place and the engine starts loading it. */
    @Synchronized
    fun loading() {
        waiting = true
        held = null
        answered = false
        failure = null
    }

    /** What to send to the page for [s] now; null = hold it back until [loaded]. */
    @Synchronized
    fun pass(s: DownloadState): DownloadState? {
        if (s.state != ModelDownloader.LISTO) return s
        if (waiting) {
            held = s
            return null
        }
        if (answered) {
            answered = false
            val f = failure
            failure = null
            return result(s, f)
        }
        return s
    }

    /** The engine finished loading ([error] null) or failed ([error] = message). What to send now, or null. */
    @Synchronized
    fun loaded(error: String?): DownloadState? {
        if (!waiting) return null
        waiting = false
        val h = held
        held = null
        if (h == null) {
            // "listo" did not arrive yet: it is changed when it comes.
            answered = true
            failure = error
            return null
        }
        return result(h, error)
    }

    private fun result(listo: DownloadState, error: String?): DownloadState =
        if (error == null) listo else DownloadState(ModelDownloader.ERROR, listo.done, listo.total, error)
}

/**
 * Process-wide state of the model download, so a screen that was recreated (or the page reloaded) sees
 * the download that is already running. Progress goes to listeners at most 4 times per second; a change
 * of step (verificando, cargando, listo, error, cancelado) always goes out.
 */
class DownloadHub(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    fun interface Listener {
        fun onDownload(s: DownloadState)
    }

    private val running = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)
    private val listeners = CopyOnWriteArrayList<Listener>()
    @Volatile private var worker: ModelDownloader? = null
    // Discard flag of a start asked while a cancelled run was still stopping (null = none).
    private var restartDiscard: Boolean? = null
    @Volatile var last: DownloadState? = null
        private set
    private var sentAt = 0L
    private var sentState = ""

    val isRunning: Boolean get() = running.get()
    val isCancelled: Boolean get() = cancelled.get()

    fun addListener(l: Listener) {
        listeners.addIfAbsent(l)
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    /** Marks the download as started; false if one is already running. */
    @Synchronized
    fun begin(done: Long, total: Long): Boolean {
        if (!running.compareAndSet(false, true)) return false
        cancelled.set(false)
        publish(DownloadState(ModelDownloader.DESCARGANDO, done, total))
        return true
    }

    fun attach(w: ModelDownloader?) {
        worker = w
        if (w != null && cancelled.get()) w.abort()
    }

    /** Asks the running download to stop (the partial file stays). False if nothing is running. */
    fun cancel(): Boolean {
        synchronized(this) {
            if (!running.get()) return false
            cancelled.set(true)
            restartDiscard = null
        }
        worker?.abort()
        return true
    }

    /**
     * A start asked while a cancelled run is still stopping (a slow connection): that run starts again
     * as soon as it stops, instead of the tap being lost. False if no cancelled run is stopping.
     */
    @Synchronized
    fun queueRestart(discard: Boolean): Boolean {
        if (!running.get() || !cancelled.get()) return false
        restartDiscard = (restartDiscard ?: false) || discard
        return true
    }

    /**
     * The run stopped with [s]. If a start was queued after a cancel (and the model is not done), the
     * download stays running and the discard flag for the new run comes back; otherwise [beforeEnd]
     * runs and the download ends with [s] (null comes back).
     */
    @Synchronized
    fun finish(s: DownloadState, beforeEnd: () -> Unit = {}): Boolean? {
        val again = restartDiscard
        restartDiscard = null
        if (again != null && s.state != ModelDownloader.LISTO) {
            worker = null
            cancelled.set(false)
            publish(DownloadState(ModelDownloader.DESCARGANDO, if (again) 0L else s.done, s.total))
            return again
        }
        beforeEnd()
        end(s)
        return null
    }

    @Synchronized
    fun publish(s: DownloadState) {
        last = s
        val now = clock()
        if (s.state == sentState && !s.terminal && now - sentAt < MIN_GAP_MS) return
        sentAt = now
        sentState = s.state
        for (l in listeners) {
            try {
                l.onDownload(s)
            } catch (e: Exception) {
                // a screen that went away must not stop the download
            }
        }
    }

    /** The download ended with [s] (listo, error or cancelado). */
    @Synchronized
    fun end(s: DownloadState) {
        restartDiscard = null
        worker = null
        last = s
        running.set(false)
        publish(s)
    }

    /** {state,done,total,msg} for "modelStatus" while running or after an error/cancel; null otherwise. */
    fun status(): JSONObject? {
        val s = last ?: return null
        return if (running.get() || s.state == ModelDownloader.ERROR || s.state == ModelDownloader.CANCELADO) s.toJson() else null
    }

    companion object {
        /** 4 progress messages per second at most. */
        const val MIN_GAP_MS = 250L
    }
}
