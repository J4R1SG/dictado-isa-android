package dev.notune.transcribe

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import dev.notune.transcribe.neo.Bridge
import dev.notune.transcribe.neo.Discovery
import dev.notune.transcribe.neo.DownloadHub
import dev.notune.transcribe.neo.DownloadState
import dev.notune.transcribe.neo.LoadGate
import dev.notune.transcribe.neo.ModelDownloader
import dev.notune.transcribe.neo.NeoClient
import dev.notune.transcribe.neo.NeoError
import dev.notune.transcribe.neo.SecureStore
import dev.notune.transcribe.neo.VoiceStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File

/**
 * Neo Records on the phone. One full-screen WebView showing only the bundled page
 * (https://appassets.androidplatform.net/assets/ui/index.html, served from the APK by
 * WebViewAssetLoader). The page never touches the network: it asks this activity through
 * the "NeoBridge" message channel (see neo/Bridge.kt), and the activity talks to the clinic
 * PC (neo/NeoClient.kt) and runs the offline voice engine (src/neo_voice.rs).
 */
class NeoActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private lateinit var client: NeoClient
    private lateinit var discovery: Discovery
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var reply: JavaScriptReplyProxy? = null

    // Voice
    private var nativeReady = false
    private var recording = false
    private var autoStop = false
    @Volatile private var lastStatus = ""
    // Set only when the speech MODEL failed to load; mic or transcription errors never set it.
    @Volatile private var modelFailed = false
    private var webDestroyed = false
    private var pendingMic: Bridge.Request? = null
    private var pendingMicAt = 0L

    // Descarga del modelo de voz (ModelDownloadService): el avance llega a la página como "model_progress".
    private val dlListener = DownloadHub.Listener { s -> onDownload(s) }
    private var askedNotifications = false
    // The page gets "listo" only once the engine loaded the downloaded model (or "error" if it failed).
    private val loadGate = LoadGate()
    private val loadTimeout = Runnable { releaseLoad(null) }

    // QR del micrófono: la página espera la respuesta de "scanQr" mientras la cámara está abierta
    private var pendingScan: Bridge.Request? = null
    private val scanLauncher = registerForActivityResult(ScanContract()) { result ->
        val req = pendingScan ?: return@registerForActivityResult
        pendingScan = null
        val key = Bridge.micQr(result.contents)
        when {
            result.contents == null -> post(Bridge.error(req.id, "No se leyó ningún código."))
            key == null -> post(Bridge.error(req.id, "Ese no es el código del micrófono. Escanea el QR de la página de dictado."))
            else -> post(Bridge.ok(req.id, JSONObject().put("qr", key)))
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // No screenshots, screen recording or previews in the app switcher: the screens show patients.
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        writeModelLanguageOnce()

        val store = SecureStore(this)
        client = NeoClient(store, deviceName = { deviceName() })
        discovery = Discovery(client)

        WebView.setWebContentsDebuggingEnabled(false)
        web = WebView(this)
        val root = FrameLayout(this)
        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        root.setBackgroundColor(if (dark) Color.rgb(0x16, 0x1a, 0x1c) else Color.rgb(0xf6, 0xf3, 0xec))
        web.setBackgroundColor(Color.TRANSPARENT)
        // The login password must never be offered to a password manager / autofill service.
        web.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        root.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
        // Every Android version takes the same path: the window is never resized by the system, the page is
        // padded by the insets below (bars, notch and keyboard). Without this, Android 8-14 mixed the old
        // "adjustResize" with the inset padding and a field being typed could end up under the keyboard.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // targetSdk 36 draws edge to edge: keep the page clear of the bars, the notch and the keyboard.
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
            )
            v.setPadding(b.left, b.top, b.right, b.bottom)
            WindowInsetsCompat.CONSUMED
        }

        setupWebView()
        ModelDownloader.hub.addListener(dlListener)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack() else finish()
            }
        })
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    private fun setupWebView() {
        val loader = WebViewAssetLoader.Builder()
            .setDomain(ASSET_HOST)
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            safeBrowsingEnabled = true
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            setGeolocationEnabled(false)
            mediaPlaybackRequiresUserGesture = true
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                // Only the bundled page; everything else (any network URL) gets an empty 404.
                if (isAppUrl(request.url)) loader.shouldInterceptRequest(request.url)?.let { return it }
                return notFound()
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                !isAppUrl(request.url)

            // Android killed the page's renderer (low memory, crash). Without this the whole app dies.
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                micCancelQuiet()
                reply = null
                (view.parent as? ViewGroup)?.removeView(view)
                if (!webDestroyed) {
                    webDestroyed = true
                    view.destroy()
                }
                main.post { if (!isFinishing && !isDestroyed) recreate() }
                return true
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) = request.deny()
            override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: GeolocationPermissions.Callback) =
                callback.invoke(origin, false, false)
            override fun onShowFileChooser(w: WebView?, cb: ValueCallback<Array<Uri>>?, p: WebChromeClient.FileChooserParams?) = false
            // The page may print patient data; nothing goes to the system log.
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?) = true
        }

        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            web.loadDataWithBaseURL(null, OLD_WEBVIEW_PAGE, "text/html", "utf-8", null)
            return
        }
        WebViewCompat.addWebMessageListener(web, "NeoBridge", setOf(ORIGIN)) { _, message, sourceOrigin, isMainFrame, proxy ->
            if (!isMainFrame || sourceOrigin.scheme != "https" || sourceOrigin.host != ASSET_HOST) return@addWebMessageListener
            reply = proxy
            onBridgeMessage(message.data)
        }
        web.loadUrl(START_URL)
    }

    private fun isAppUrl(url: Uri): Boolean =
        url.scheme == "https" && url.host == ASSET_HOST && url.port == -1 &&
            (url.path ?: "").startsWith("/assets/ui/") && !(url.path ?: "").contains("..")

    private fun notFound() =
        WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))

    // ------------------------------------------------------------------ bridge

    private fun post(msg: String) {
        if (Looper.myLooper() == Looper.getMainLooper()) reply?.postMessage(msg)
        else main.post { reply?.postMessage(msg) }
    }

    private fun event(name: String, data: Any?) = post(Bridge.event(name, data))

    private fun onBridgeMessage(data: String?) {
        val req = Bridge.parse(data)
        if (req == null) {
            Bridge.unknownOp(data)?.let { post(it) }
            return
        }
        val a = req.args
        when (req.op) {
            "discover" -> work(req) { JSONObject().put("pcs", discovery.find()).put("last", client.last() ?: JSONObject.NULL) }
            "connect" -> work(req) { client.connect(a.opt("host") as? String, a.opt("port") as? Int) }
            "forget" -> {
                micCancelQuiet()
                work(req) { client.forget(); JSONObject() }
            }
            "login" -> work(req) { JSONObject().put("user", client.login(a.opt("user") as? String, a.opt("pass") as? String)) }
            "logout" -> {
                micCancelQuiet()
                work(req) { client.logout(); JSONObject() }
            }
            "me" -> work(req) { client.me() ?: JSONObject.NULL }
            "changePassword" -> work(req) {
                client.changePassword(a.opt("old") as? String, a.opt("new") as? String)
                JSONObject()
            }
            "api" -> work(req) { client.api(a.opt("method"), a.opt("path"), a.opt("body")) }
            "micStart" -> micStart(req)
            "micStop" -> {
                if (recording) {
                    recording = false
                    stopRecording()
                }
                post(Bridge.ok(req.id, JSONObject()))
            }
            "micCancel" -> {
                micCancelQuiet()
                post(Bridge.ok(req.id, JSONObject()))
            }
            "modelStatus" -> post(Bridge.ok(req.id, modelStatus()))
            "importModel" -> {
                micCancelQuiet()
                startActivity(Intent(this, ModelsActivity::class.java))
                post(Bridge.ok(req.id, JSONObject()))
            }
            "deviceName" -> post(Bridge.ok(req.id, JSONObject().put("name", deviceName())))
            "scanQr" -> scanQr(req)
            "modelDownload" -> modelDownload(req)
            "modelDownloadCancel" -> {
                ModelDownloadService.cancel()
                post(Bridge.ok(req.id, JSONObject()))
            }
        }
    }

    // ------------------------------------------------------------------ model download

    /**
     * Starts downloading the recommended voice model. Answers {state:"descargando"} (progress follows as
     * "model_progress" events), or {state:"datos"} on mobile data unless args.allowMobile is true (the page
     * asks the doctor and calls again). args.discard throws away a partial download first.
     */
    private fun modelDownload(req: Bridge.Request) {
        val running = JSONObject().put("state", ModelDownloader.DESCARGANDO)
        // A download that was cancelled but is still stopping goes on to ModelDownloadService.start,
        // which starts it again as soon as it stops (the tap is not lost).
        if (ModelDownloader.hub.isRunning && !ModelDownloader.hub.isCancelled) {
            post(Bridge.ok(req.id, running))
            return
        }
        when (ModelDownloadService.networkCheck(this, req.args.optBoolean("allowMobile", false))) {
            ModelDownloader.SIN_RED -> {
                post(Bridge.error(req.id, ModelDownloader.MSG_SIN_INTERNET))
                return
            }
            ModelDownloader.DATOS -> {
                post(Bridge.ok(req.id, JSONObject().put("state", ModelDownloader.DATOS).put("msg", ModelDownloader.MSG_DATOS)))
                return
            }
        }
        micCancelQuiet()
        val err = ModelDownloadService.start(this, req.args.optBoolean("discard", false))
        if (err != null) {
            post(Bridge.error(req.id, err))
            return
        }
        post(Bridge.ok(req.id, running))
        askNotificationsOnce()
    }

    /** Android 13+: ask once to show the download's progress notification (the download works without it). */
    private fun askNotificationsOnce() {
        if (askedNotifications || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        askedNotifications = true
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
    }

    /** From the download thread (ModelDownloader.hub), at most 4 times per second. */
    private fun onDownload(s: DownloadState) {
        // The model is in place and selected: load it now, so the first dictation is quick. "listo" is
        // held back until the engine says the model loaded.
        if (s.state == ModelDownloader.CARGANDO) loadGate.loading()
        loadGate.pass(s)?.let { event("model_progress", it.toJson()) }
        if (s.state == ModelDownloader.CARGANDO) main.post { reloadAfterDownload() }
    }

    private fun reloadAfterDownload() {
        if (isFinishing || isDestroyed || !libsLoaded) {
            // Nothing loads it now: it loads the next time the app opens, so "listo" can go out.
            releaseLoad(null)
            return
        }
        lastStatus = "Loading model..."
        modelFailed = false
        main.removeCallbacks(loadTimeout)
        main.postDelayed(loadTimeout, LOAD_WAIT_MS)
        try {
            reloadModelNative(this)
        } catch (t: Throwable) {
            Log.w(TAG, "model reload failed: ${t.javaClass.simpleName}")
            releaseLoad(null)
        }
    }

    /** The engine finished loading the downloaded model ([error] null) or failed: tell the page now. */
    private fun releaseLoad(error: String?) {
        main.removeCallbacks(loadTimeout)
        loadGate.loaded(error)?.let { event("model_progress", it.toJson()) }
    }

    /** Abre la cámara para leer el QR del micrófono (otra PC). La cámara la pide el lector la primera vez. */
    private fun scanQr(req: Bridge.Request) {
        micCancelQuiet()
        pendingScan?.let { post(Bridge.error(it.id, "No se leyó ningún código.")) }
        pendingScan = req
        val opts = ScanOptions()
            .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setPrompt("Apunta al código QR de la otra computadora")
            .setBeepEnabled(false)
            .setOrientationLocked(false)
        try {
            scanLauncher.launch(opts)
        } catch (e: Exception) {
            pendingScan = null
            post(Bridge.error(req.id, "No se pudo abrir la cámara. Escribe el código de 4 números."))
        }
    }

    /** Runs a blocking op off the main thread and answers the page. Errors never carry internals. */
    private fun work(req: Bridge.Request, block: () -> Any?) {
        scope.launch {
            val msg = try {
                Bridge.ok(req.id, withContext(Dispatchers.IO) { block() })
            } catch (e: NeoError) {
                Bridge.error(req.id, e.message ?: NeoClient.MSG_FALLA, e.status)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "op ${req.op} failed: ${e.javaClass.simpleName}")
                Bridge.error(req.id, NeoClient.MSG_FALLA)
            }
            post(msg)
        }
    }

    private fun deviceName(): String {
        val n = try {
            Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME)
        } catch (e: Exception) {
            null
        }
        return Bridge.cleanName(if (n.isNullOrBlank()) "${Build.MANUFACTURER} ${Build.MODEL}" else n, "Teléfono")
    }

    // ------------------------------------------------------------------ voice

    private fun ensureNative(): Boolean {
        if (!libsLoaded) return false
        if (!nativeReady) {
            initNative(this) // also starts loading the model in the background
            nativeReady = true
        }
        return true
    }

    private fun micStart(req: Bridge.Request) {
        if (!ModelStore.hasAnyModel(this)) {
            post(Bridge.error(req.id, "Falta el modelo de voz. Toca «Descargar modelo de voz»."))
            return
        }
        if (!libsLoaded) {
            post(Bridge.error(req.id, "El dictado no funciona en este teléfono. Puedes escribir tu respuesta."))
            return
        }
        autoStop = req.args.optBoolean("autoStop", false)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startMic(req)
            return
        }
        pendingMic?.let { post(Bridge.error(it.id, getString(R.string.mic_denied))) }
        pendingMic = req
        pendingMicAt = SystemClock.elapsedRealtime()
        MaterialAlertDialogBuilder(this)
            .setTitle("Micrófono")
            .setMessage(R.string.mic_rationale)
            .setCancelable(false)
            .setPositiveButton("Continuar") { _, _ -> requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC) }
            .setNegativeButton("Ahora no") { _, _ -> failPendingMic(getString(R.string.mic_denied)) }
            .show()
    }

    private fun failPendingMic(message: String) {
        pendingMic?.let { post(Bridge.error(it.id, message)) }
        pendingMic = null
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_MIC) return
        val req = pendingMic ?: return
        pendingMic = null
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        when {
            !granted -> post(Bridge.error(req.id, getString(R.string.mic_denied)))
            // The page stops waiting after 15 s; don't start a recording it no longer expects.
            SystemClock.elapsedRealtime() - pendingMicAt > 13_000 ->
                post(Bridge.error(req.id, "Listo, ya hay permiso. Toca el micrófono otra vez para dictar."))
            else -> startMic(req)
        }
    }

    private fun startMic(req: Bridge.Request) {
        if (!ensureNative()) {
            post(Bridge.error(req.id, "El dictado no funciona en este teléfono. Puedes escribir tu respuesta."))
            return
        }
        if (recording) cancelRecording()
        lastStatus = "" // an old mic error must not describe this recording
        startRecording(autoStop)
        recording = true
        post(Bridge.ok(req.id, JSONObject()))
    }

    private fun micCancelQuiet() {
        if (recording) {
            recording = false
            cancelRecording()
        }
    }

    private fun modelStatus(): JSONObject {
        val has = ModelStore.hasAnyModel(this)
        val active = if (has) ModelStore.ensureValidSelection(this) else ""
        val s = lastStatus
        val failed = has && modelFailed
        val status = when {
            !has -> "Falta el modelo de voz. Toca «Descargar modelo de voz»."
            failed -> "El modelo de voz no cargó. Toca «Importar modelo» y elige el archivo otra vez."
            s.startsWith("Loading") || s.startsWith("Waiting") || s.startsWith("Checking") -> "Cargando el modelo de voz…"
            else -> "Listo para dictar."
        }
        // Warm the engine up while the doctor is on the note screen, so the first dictation is quick.
        if (has && !failed && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            ensureNative()
        }
        val o = JSONObject()
            .put("ready", has && !failed)
            .put("name", if (!has) "" else active.ifEmpty { getString(R.string.models_builtin) })
            .put("status", status)
            .put("canDownload", true)
        // A download that is running, or that stopped with an error or a cancel: the page redraws it.
        // After the app was closed, a partial file left behind shows as a cancelled download.
        val dl = ModelDownloader.hub.status() ?: if (has) null else ModelDownloadService.leftoverPartial(this)?.toJson()
        dl?.let { o.put("download", it) }
        // A model is in use: partial files nobody will continue only take space.
        if (has && !failed) ModelDownloadService.cleanPartials(this)
        return o
    }

    /** Spanish hint for models that take a language (harmless for Parakeet, which detects it). */
    private fun writeModelLanguageOnce() {
        try {
            val f = File(filesDir, "model_language")
            if (!f.exists()) f.writeText("es-ES")
        } catch (e: Exception) {
            Log.w(TAG, "could not write model_language")
        }
    }

    // Called by the Rust voice session (src/voice_session.rs) from its own threads.

    fun onStatusUpdate(status: String) {
        lastStatus = status
        if (VoiceStatus.isLoadFailure(status)) modelFailed = true
        else if (VoiceStatus.clearsLoadFailure(status)) modelFailed = false
        event("mic_status", JSONObject().put("status", status))
        if (status.startsWith("Ready")) releaseLoad(null)
        else if (VoiceStatus.isLoadFailure(status)) releaseLoad(MSG_NO_CARGO)
    }

    fun onAudioLevel(level: Float) {
        if (level.isNaN()) return
        event("mic_level", level.toDouble())
    }

    fun onTextTranscribed(text: String) {
        event("mic_text", JSONObject().put("text", text))
    }

    fun onAutoStop() {
        main.post {
            if (recording && autoStop) {
                recording = false
                stopRecording()
            }
        }
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onResume() {
        super.onResume()
        // Back from the model screen: its reload reported there, so forget a stale status here.
        if (lastStatus.startsWith("Error")) lastStatus = ""
        modelFailed = false
    }

    override fun onStop() {
        super.onStop()
        // Never keep the microphone on in the background.
        micCancelQuiet()
    }

    override fun onDestroy() {
        ModelDownloader.hub.removeListener(dlListener)
        main.removeCallbacks(loadTimeout)
        micCancelQuiet()
        if (nativeReady) {
            try {
                cleanupNative(this)
            } catch (t: Throwable) {
                // ignore
            }
        }
        scope.cancel()
        reply = null
        if (!webDestroyed) {
            webDestroyed = true
            web.destroy()
        }
        super.onDestroy()
    }

    private external fun initNative(activity: NeoActivity)
    private external fun cleanupNative(activity: NeoActivity)
    private external fun startRecording(autoStop: Boolean)
    private external fun stopRecording()
    private external fun cancelRecording()
    private external fun reloadModelNative(activity: NeoActivity)

    companion object {
        private const val TAG = "NeoRecords"
        private const val REQ_MIC = 401
        private const val REQ_NOTIF = 402
        /** Longest wait for the engine to load a downloaded model before "listo" goes out anyway. */
        private const val LOAD_WAIT_MS = 3L * 60 * 1000
        private const val MSG_NO_CARGO = "El modelo de voz se descargó, pero no cargó. Cierra la app y ábrela otra vez."
        const val ASSET_HOST = "appassets.androidplatform.net"
        const val ORIGIN = "https://$ASSET_HOST"
        const val START_URL = "$ORIGIN/assets/ui/index.html"
        private const val OLD_WEBVIEW_PAGE = "<!doctype html><meta charset=utf-8>" +
            "<meta name=viewport content='width=device-width,initial-scale=1'>" +
            "<body style='font:20px sans-serif;padding:24px'>Neo Records necesita una versión más nueva de " +
            "«Android System WebView». Actualízala en Play Store y vuelve a abrir la app.</body>"

        private val libsLoaded: Boolean = try {
            try {
                System.loadLibrary("c++_shared")
            } catch (e: UnsatisfiedLinkError) {
                // linked statically on some builds
            }
            System.loadLibrary("android_transcribe_app")
            true
        } catch (e: UnsatisfiedLinkError) {
            Log.e(TAG, "native voice library missing", e)
            false
        }
    }
}
