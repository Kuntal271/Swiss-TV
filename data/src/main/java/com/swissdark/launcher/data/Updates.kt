package com.swissdark.launcher.data

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Updates this app from its GitHub releases, each of which has an `update.json` next to the APK.
 * An app may update itself without asking when the signature is the same; if the firmware asks
 * anyway, the state becomes [State.Confirm].
 */
class Updates(private val context: Context, private val http: OkHttpClient, private val scope: CoroutineScope) {
    /** The contents of `update.json`. */
    data class Meta(val versionCode: Int, val versionName: String, val url: String, val sha256: String?) {
        companion object {
            /** Null unless it offers something newer than [currentCode]. */
            fun parse(text: String, currentCode: Int): Meta? = runCatching {
                val o = Json.parseToJsonElement(text).jsonObject
                Meta(
                    versionCode = o["versionCode"]?.jsonPrimitive?.int ?: return null,
                    versionName = o["versionName"]?.jsonPrimitive?.content ?: return null,
                    url = o["url"]?.jsonPrimitive?.content ?: return null,
                    sha256 = o["sha256"]?.jsonPrimitive?.content,
                )
            }.getOrNull()?.takeIf { it.versionCode > currentCode && it.url.startsWith("https://") }
        }
    }

    private sealed interface State {
        data object Idle : State
        data object Checking : State
        data object UpToDate : State
        data class Available(val meta: Meta) : State
        data class Downloading(val percent: Int) : State
        data object Installing : State
        /** The firmware wants its own dialog, which [installer] opens. It must start from the foreground. */
        data class Confirm(val installer: Intent) : State
        data object Failed : State
    }

    private val state = MutableStateFlow<State>(State.Idle)
    private val labelFlow = MutableStateFlow(labelOf(State.Idle))

    /** The state as text. The settings screen knows these texts and says them its own way. */
    val label: StateFlow<String> get() = labelFlow

    private val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)

    init {
        scope.launch { state.collect { labelFlow.value = labelOf(it) } }
    }

    private fun labelOf(s: State): String = when (s) {
        is State.Idle -> "OK checks"
        is State.Checking -> "Checking…"
        is State.UpToDate -> "Up to date"
        is State.Available -> "${s.meta.versionName} · OK installs"
        is State.Downloading -> "Downloading ${s.percent}%"
        is State.Installing -> "Installing…"
        is State.Confirm -> "Confirm · OK installs"
        is State.Failed -> "Failed · OK retries"
    }

    private fun installFailed(detail: String?, cause: Throwable? = null) {
        Log.w(TAG, "update failed: $detail", cause)
        state.value = State.Failed
    }

    private fun currentCode(): Int = context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode.toInt()

    /**
     * The settings row was clicked: installs what is on offer, else checks. The installer's
     * dialog must be opened from the visible [activity], because this TV cancels activity
     * starts that no user interaction backs.
     */
    fun ok(activity: Activity? = null) {
        when (val s = state.value) {
            is State.Available -> install(s.meta)
            is State.Confirm -> try {
                (activity ?: context).startActivity(s.installer.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: Exception) {
                installFailed("installer dialog", e)
            }
            else -> check(manual = true)
        }
    }

    /** Checks at most once a day. */
    fun maybeAutoCheck() {
        val last = prefs.getLong("lastCheck", 0L)
        if (System.currentTimeMillis() - last < TimeUnit.HOURS.toMillis(24)) return
        check(manual = false)
    }

    /** The preview build must never update: the releases are the real launcher. */
    private val off = context.packageName.endsWith(".preview")

    fun check(manual: Boolean) {
        if (off) return
        if (state.value is State.Checking || state.value is State.Downloading) return
        state.value = State.Checking
        scope.launch {
            try {
                val text = withContext(Dispatchers.IO) {
                    // The query string gets past GitHub's edge cache, which can be minutes behind.
                    val url = METADATA + "?t=" + System.currentTimeMillis() / 1000
                    http.newCall(Request.Builder().url(url).cacheControl(CacheControl.FORCE_NETWORK).build()).execute().use { r ->
                        if (!r.isSuccessful) error("HTTP ${r.code}")
                        r.body?.string() ?: error("empty")
                    }
                }
                prefs.edit().putLong("lastCheck", System.currentTimeMillis()).apply()
                val meta = Meta.parse(text, currentCode())
                state.value = if (meta != null) State.Available(meta) else State.UpToDate
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "check failed", e)
                state.value = if (manual) State.Failed else State.Idle
            }
        }
    }

    private fun install(meta: Meta) {
        state.value = State.Downloading(0)
        scope.launch {
            try {
                val apk = withContext(Dispatchers.IO) { download(meta) }
                state.value = State.Installing
                withContext(Dispatchers.IO) { commit(apk) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                installFailed("download or install", e)
            }
        }
    }

    /** Throws when the download fails or does not match the checksum. */
    private fun download(meta: Meta): File {
        val out = File(context.cacheDir, "update.apk")
        http.newCall(Request.Builder().url(meta.url).build()).execute().use { r ->
            if (!r.isSuccessful) error("download HTTP ${r.code}")
            val body = r.body ?: error("empty download")
            val total = body.contentLength()
            val md = MessageDigest.getInstance("SHA-256")
            body.byteStream().use { src ->
                DigestInputStream(src, md).use { dig ->
                    out.outputStream().use { f ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        while (true) {
                            val n = dig.read(buf)
                            if (n < 0) break
                            f.write(buf, 0, n)
                            done += n
                            if (total > 0) {
                                val pct = (done * 100 / total).toInt()
                                val cur = state.value
                                if (cur is State.Downloading && cur.percent != pct && pct % 5 == 0) state.value = State.Downloading(pct)
                            }
                        }
                    }
                }
            }
            meta.sha256?.let { want ->
                val got = md.digest().joinToString("") { "%02x".format(it) }
                if (!got.equals(want, ignoreCase = true)) error("checksum mismatch")
            }
        }
        return out
    }

    private fun commit(apk: File) {
        val pi = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        val sessionId = pi.createSession(params)
        val session = pi.openSession(sessionId)
        context.registerReceiver(receiver, IntentFilter(ACTION_STATUS), Context.RECEIVER_NOT_EXPORTED)
        val callback = PendingIntent.getBroadcast(
            context, sessionId,
            Intent(ACTION_STATUS).setPackage(context.packageName).putExtra("session", sessionId),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session.openWrite("base", 0, apk.length()).use { out ->
            apk.inputStream().use { it.copyTo(out) }
            session.fsync(out)
        }
        session.commit(callback.intentSender)
        // This TV does not report every session that dies.
        scope.launch {
            delay(25_000)
            if (state.value is State.Installing) installFailed("the installer did not answer")
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            runCatching { c.unregisterReceiver(this) }
            when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    // This TV cancels activity starts from a receiver, so [ok] has to open the dialog.
                    val dialog = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    else @Suppress("DEPRECATION") i.getParcelableExtra(Intent.EXTRA_INTENT)
                    if (dialog != null) state.value = State.Confirm(dialog) else installFailed("no installer dialog")
                }
                PackageInstaller.STATUS_SUCCESS -> state.value = State.Installing
                else -> installFailed(i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
            }
        }
    }

    private companion object {
        const val TAG = "SwissUpdates"
        const val METADATA = "https://github.com/Kuntal271/Swiss-TV/releases/latest/download/update.json"
        const val ACTION_STATUS = "com.swissdark.launcher.INSTALL_STATUS"
    }
}
