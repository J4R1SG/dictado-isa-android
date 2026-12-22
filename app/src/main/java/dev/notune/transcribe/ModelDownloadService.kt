package dev.notune.transcribe

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import dev.notune.transcribe.neo.DownloadHub
import dev.notune.transcribe.neo.DownloadState
import dev.notune.transcribe.neo.HttpsTransport
import dev.notune.transcribe.neo.ModelDownloader
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Downloads the recommended voice model (ModelStore.RECOMMENDED_*) in the foreground, so it keeps going
 * with the screen off or in another app. The notification shows only the progress, never patient data.
 * The state lives in ModelDownloader.hub, so NeoActivity sees the download again after being recreated.
 */
class ModelDownloadService : Service() {

    private val main = Handler(Looper.getMainLooper())
    // Set by the download thread itself, so a new download right after the last one ends is never lost.
    private val working = AtomicBoolean(false)
    private var lastStartId = 0
    private var shownPct = -1
    private var shownState = ""

    private val listener = DownloadHub.Listener { s -> main.post { showProgress(s) } }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(
            NotificationChannel(CHANNEL, "Descarga del modelo de voz", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            }
        )
        ModelDownloader.hub.addListener(listener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val hub = ModelDownloader.hub
        lastStartId = startId
        // Always go to the foreground first: Android requires it soon after startForegroundService.
        goForeground(notification(hub.last))
        if (intent?.action == ACTION_CANCEL) {
            hub.cancel()
            if (!working.get()) finish()
            return START_NOT_STICKY
        }
        if (!hub.isRunning) {
            if (!working.get()) finish()
            return START_NOT_STICKY
        }
        if (working.compareAndSet(false, true)) {
            val discard = intent?.getBooleanExtra(EXTRA_DISCARD, false) ?: false
            Thread({ work(discard) }, "model-download").start()
        }
        return START_NOT_STICKY
    }

    private fun goForeground(n: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    private fun work(first: Boolean) {
        val hub = ModelDownloader.hub
        var discard = first
        while (true) {
            val end = runOnce(discard)
            // «Continuar» tapped while the cancelled run was still stopping: run again instead of ending.
            val again = hub.finish(end) { working.set(false) } ?: break
            discard = again
        }
        main.post { if (!working.get()) finish() }
    }

    private fun runOnce(discard: Boolean): DownloadState {
        val hub = ModelDownloader.hub
        val total = ModelStore.RECOMMENDED_BYTES
        var end: DownloadState
        val wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NeoRecords:modelo")
        val wifi = wifiLock()
        try {
            wake.acquire(3 * 60 * 60 * 1000L)
            try {
                wifi?.acquire()
            } catch (e: Exception) {
                // not needed for the download itself
            }
            val d = ModelDownloader(
                dir = ModelStore.modelsDir(this),
                fileName = ModelStore.RECOMMENDED_FILE,
                totalBytes = total,
                sha256 = ModelStore.RECOMMENDED_SHA256,
                url = ModelStore.RECOMMENDED_URL,
                transport = HttpsTransport(),
                freeSpace = { filesDir.usableSpace },
                isCancelled = { hub.isCancelled },
                progress = { hub.publish(it) },
            )
            hub.attach(d)
            val r = d.run(discard)
            end = if (r.state == ModelDownloader.CARGANDO) {
                // Select it before telling the screens, which then reload the engine with it.
                ModelStore.setActiveModel(this, ModelStore.RECOMMENDED_FILE)
                hub.publish(r)
                DownloadState(ModelDownloader.LISTO, total, total)
            } else {
                r
            }
        } catch (e: Exception) {
            Log.w(TAG, "model download failed: ${e.javaClass.simpleName}")
            end = DownloadState(ModelDownloader.ERROR, 0, total, ModelDownloader.MSG_SITIO)
        } finally {
            try {
                if (wifi?.isHeld == true) wifi.release()
            } catch (e: Exception) {
                // ignore
            }
            if (wake.isHeld) wake.release()
        }
        return end
    }

    @Suppress("DEPRECATION")
    private fun wifiLock(): WifiManager.WifiLock? = try {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wm.createWifiLock(mode, "NeoRecords:modelo").apply { setReferenceCounted(false) }
    } catch (e: Exception) {
        null
    }

    private fun finish() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(lastStartId)
    }

    private fun showProgress(s: DownloadState) {
        if (!working.get() || s.terminal) return
        val pct = percent(s)
        if (pct == shownPct && s.state == shownState) return
        shownPct = pct
        shownState = s.state
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(s))
    }

    private fun notification(s: DownloadState?): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, NeoActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val cancel = PendingIntent.getService(
            this, 1, Intent(this, ModelDownloadService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val pct = if (s == null) 0 else percent(s)
        val text = when (s?.state) {
            ModelDownloader.VERIFICANDO -> "Revisando el archivo…"
            ModelDownloader.CARGANDO -> "Preparando el modelo de voz…"
            else -> "Descargando… $pct %"
        }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Descarga del modelo de voz")
            .setContentText(text)
            .setProgress(100, pct, s?.state == ModelDownloader.VERIFICANDO || s?.state == ModelDownloader.CARGANDO)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Cancelar", cancel).build())
            .build()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15+ limits data-sync work to about 6 hours: stop, the partial file stays.
        ModelDownloader.hub.cancel()
        finish()
    }

    override fun onDestroy() {
        ModelDownloader.hub.removeListener(listener)
        // Killed while working (should not happen in the foreground): stop the download thread too.
        if (working.get()) ModelDownloader.hub.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "NeoRecords"
        private const val CHANNEL = "model_download"
        private const val NOTIFICATION_ID = 4101
        private const val ACTION_CANCEL = "dev.notune.transcribe.CANCEL_MODEL_DOWNLOAD"
        private const val EXTRA_DISCARD = "discard"

        private fun percent(s: DownloadState): Int =
            if (s.total <= 0) 0 else (s.done * 100 / s.total).toInt().coerceIn(0, 100)

        /**
         * The phone's connection for the download: null = go ahead, ModelDownloader.SIN_RED = no internet,
         * ModelDownloader.DATOS = mobile or metered data and [allowMobile] is false.
         */
        @JvmStatic
        fun networkCheck(ctx: Context, allowMobile: Boolean): String? {
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
                ?: return ModelDownloader.networkDecision(true, false, allowMobile)
            val n = cm.activeNetwork
            val caps = if (n == null) null else cm.getNetworkCapabilities(n)
            val connected = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val metered = cm.isActiveNetworkMetered ||
                (caps != null && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
            return ModelDownloader.networkDecision(connected, metered, allowMobile)
        }

        /**
         * Starts the download (or does nothing if one is running). [discard] throws away a partial file
         * first. Returns null when started or already running, or a Spanish message when it can't start.
         */
        @JvmStatic
        fun start(ctx: Context, discard: Boolean): String? {
            val hub = ModelDownloader.hub
            // A cancelled run that is still stopping starts again by itself as soon as it stops.
            if (hub.queueRestart(discard)) return null
            val part = File(ModelStore.modelsDir(ctx), ModelStore.RECOMMENDED_FILE + ".part")
            val have = if (discard || !part.exists()) 0L else part.length().coerceAtMost(ModelStore.RECOMMENDED_BYTES)
            if (!hub.begin(have, ModelStore.RECOMMENDED_BYTES)) return null
            return try {
                ctx.startForegroundService(Intent(ctx, ModelDownloadService::class.java).putExtra(EXTRA_DISCARD, discard))
                null
            } catch (e: Exception) {
                Log.w(TAG, "could not start the model download: ${e.javaClass.simpleName}")
                hub.end(DownloadState(ModelDownloader.ERROR, have, ModelStore.RECOMMENDED_BYTES, ModelDownloader.MSG_NO_EMPIEZA))
                ModelDownloader.MSG_NO_EMPIEZA
            }
        }

        /** True when the recommended model is already on the phone, complete (nothing to download). */
        @JvmStatic
        fun recommendedInstalled(ctx: Context): Boolean {
            val f = File(ModelStore.modelsDir(ctx), ModelStore.RECOMMENDED_FILE)
            return f.isFile && f.length() == ModelStore.RECOMMENDED_BYTES
        }

        /**
         * Deletes partial files nobody will use: imports that died (any other "*.part" not written for a
         * while) and, once a model is in use and nothing downloads, the download's own partial file.
         */
        @JvmStatic
        fun cleanPartials(ctx: Context) {
            try {
                val dir = ModelStore.modelsDir(ctx)
                val files = dir.listFiles() ?: return
                val drop = !ModelDownloader.hub.isRunning && ModelStore.hasAnyModel(ctx)
                val gone = ModelDownloader.partialsToDelete(
                    files.filter { it.isFile }.map { Pair(it.name, it.lastModified()) },
                    ModelStore.RECOMMENDED_FILE + ".part",
                    System.currentTimeMillis(),
                    drop,
                )
                for (name in gone) {
                    // Check again right before deleting: a download may have started meanwhile.
                    if (name == ModelStore.RECOMMENDED_FILE + ".part" && ModelDownloader.hub.isRunning) continue
                    File(dir, name).delete()
                }
            } catch (e: Exception) {
                Log.w(TAG, "could not clean partial files: ${e.javaClass.simpleName}")
            }
        }

        /**
         * A partial download left from before (the app was closed): {state:"cancelado",done,total} so the
         * page offers «Continuar» or «Empezar de nuevo». Null when there is none or a download is running.
         */
        @JvmStatic
        fun leftoverPartial(ctx: Context): DownloadState? {
            if (ModelDownloader.hub.isRunning) return null
            val part = File(ModelStore.modelsDir(ctx), ModelStore.RECOMMENDED_FILE + ".part")
            if (!part.isFile || part.length() <= 0) return null
            val total = ModelStore.RECOMMENDED_BYTES
            return DownloadState(ModelDownloader.CANCELADO, part.length().coerceAtMost(total), total)
        }

        /** Stops a running download; the partial file stays so it can continue later. */
        @JvmStatic
        fun cancel() {
            ModelDownloader.hub.cancel()
        }
    }
}
