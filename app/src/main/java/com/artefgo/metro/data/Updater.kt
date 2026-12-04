package com.artefgo.metro.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.artefgo.metro.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class ReleaseInfo(val versionCode: Int, val versionName: String, val apkUrl: String, val sizeBytes: Long)

sealed class UpdateState {
    data object Idle : UpdateState()
    data object Checking : UpdateState()
    data object UpToDate : UpdateState()
    data class Available(val release: ReleaseInfo) : UpdateState()
    data class Downloading(val release: ReleaseInfo, val progress: Float) : UpdateState()
    data class Ready(val release: ReleaseInfo, val file: File) : UpdateState()
    data class Error(val message: String) : UpdateState()
}

/** Busca la última versión publicada en GitHub Releases, la descarga y lanza el instalador de Android. */
object Updater {
    private const val RELEASE_API =
        "https://api.github.com/repos/geospock13-hash/launcherXtrons/releases/tags/latest"

    val currentVersionCode: Int get() = BuildConfig.VERSION_CODE
    val currentVersionName: String get() = BuildConfig.VERSION_NAME

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state

    suspend fun check(silent: Boolean = false) {
        val s = _state.value
        if (s is UpdateState.Checking || s is UpdateState.Downloading) return
        if (!silent) _state.value = UpdateState.Checking
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val conn = (URL(RELEASE_API).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 15_000
                    setRequestProperty("Accept", "application/vnd.github+json")
                }
                try {
                    if (conn.responseCode != 200) error("GitHub respondió ${conn.responseCode}")
                    val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                    val body = json.optString("body", "")
                    val code = Regex("""versionCode:\s*(\d+)""").find(body)?.groupValues?.get(1)?.toIntOrNull()
                        ?: error("La versión publicada no indica su número")
                    val assets = json.getJSONArray("assets")
                    var url: String? = null
                    var size = 0L
                    for (i in 0 until assets.length()) {
                        val a = assets.getJSONObject(i)
                        if (a.getString("name").endsWith(".apk")) {
                            url = a.getString("browser_download_url")
                            size = a.optLong("size", 0L)
                            break
                        }
                    }
                    ReleaseInfo(code, "1.0.$code", url ?: error("No hay APK en la versión publicada"), size)
                } finally {
                    conn.disconnect()
                }
            }
        }
        result.fold(
            onSuccess = { r ->
                _state.value = if (r.versionCode > currentVersionCode) UpdateState.Available(r)
                else if (silent) UpdateState.Idle else UpdateState.UpToDate
            },
            onFailure = { e ->
                _state.value = if (silent) UpdateState.Idle
                else UpdateState.Error("No se pudo buscar: ${e.message ?: "sin conexión"}")
            }
        )
    }

    suspend fun download(context: Context, release: ReleaseInfo) {
        _state.value = UpdateState.Downloading(release, 0f)
        val dir = context.getExternalFilesDir(null) ?: context.cacheDir
        val out = File(dir, "ArtefgoMetro-update.apk")
        val ok = withContext(Dispatchers.IO) {
            runCatching {
                val conn = openFollowingRedirects(URL(release.apkUrl))
                val total = conn.contentLengthLong.takeIf { it > 0 } ?: release.sizeBytes
                conn.inputStream.use { input ->
                    out.outputStream().use { output ->
                        val buf = ByteArray(64 * 1024)
                        var read = 0L
                        var lastPct = -1
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            read += n
                            if (total > 0) {
                                val pct = (read * 100 / total).toInt()
                                if (pct != lastPct) {
                                    lastPct = pct
                                    _state.value = UpdateState.Downloading(release, pct / 100f)
                                }
                            }
                        }
                    }
                }
                conn.disconnect()
            }
        }
        _state.value = ok.fold(
            onSuccess = { UpdateState.Ready(release, out) },
            onFailure = { UpdateState.Error(it.message ?: "Error al descargar") }
        )
    }

    /** GitHub redirige la descarga a otro dominio; se siguen las redirecciones a mano. */
    private fun openFollowingRedirects(start: URL): HttpURLConnection {
        var url = start
        repeat(6) {
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = false
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location") ?: error("Redirección sin destino")
                conn.disconnect()
                url = URL(url, location)
            } else {
                if (code != 200) {
                    conn.disconnect()
                    error("Descarga falló ($code)")
                }
                return conn
            }
        }
        error("Demasiadas redirecciones")
    }

    /** true si se abrió el instalador; false si primero hay que permitir "instalar apps desconocidas". */
    fun install(context: Context, file: File): Boolean {
        val pm = context.packageManager
        if (!pm.canRequestPackageInstalls()) {
            val i = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(i) }
            return false
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        val i = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(i) }.isSuccess
    }
}
