package com.artefgo.metro.data

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class NowPlaying(
    val title: String,
    val artist: String,
    val appName: String,
    val packageName: String,
    val art: ImageBitmap?,
    val isPlaying: Boolean,
    val durationMs: Long,
    val positionMs: Long,
    val positionUpdateTime: Long,
    val speed: Float
) {
    fun currentPosition(): Long {
        if (!isPlaying) return positionMs
        val p = positionMs + ((SystemClock.elapsedRealtime() - positionUpdateTime) * speed).toLong()
        return if (durationMs > 0) p.coerceIn(0, durationMs) else p
    }
}

/**
 * Lee la canción de cualquier app con sesión multimedia: Spotify, YouTube Music, Poweramp,
 * Tidal, Deezer, Apple Music, la app de música Bluetooth de la radio, etc.
 * Requiere que el usuario active el "acceso a notificaciones" para este launcher.
 */
object MediaHub {
    private val _now = MutableStateFlow<NowPlaying?>(null)
    val nowPlaying: StateFlow<NowPlaying?> = _now
    private val _hasAccess = MutableStateFlow(false)
    val hasAccess: StateFlow<Boolean> = _hasAccess

    private var appContext: Context? = null
    private var msm: MediaSessionManager? = null
    private var registered = false
    private val controllers = mutableListOf<MediaController>()
    private var current: MediaController? = null
    private val main = Handler(Looper.getMainLooper())

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { list ->
        setControllers(list ?: emptyList())
    }

    private val callback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) = pick()
        override fun onMetadataChanged(metadata: MediaMetadata?) = pick()
        override fun onSessionDestroyed() {
            val m = msm
            val c = appContext
            if (m != null && c != null) setControllers(sessions(m, c)) else pick()
        }
    }

    fun hasNotificationAccess(ctx: Context): Boolean =
        NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)

    fun start(ctx: Context) {
        val c = ctx.applicationContext
        appContext = c
        registerMetaReceiver(c)
        _hasAccess.value = hasNotificationAccess(c)
        if (!_hasAccess.value) return
        val m = msm ?: c.getSystemService(MediaSessionManager::class.java)?.also { msm = it } ?: return
        if (!registered) {
            try {
                m.addOnActiveSessionsChangedListener(sessionsListener, listenerComponent(c), main)
                registered = true
            } catch (_: SecurityException) {
                return
            }
        }
        setControllers(sessions(m, c))
    }

    private fun listenerComponent(c: Context) = ComponentName(c, MediaListenerService::class.java)

    private fun sessions(m: MediaSessionManager, c: Context): List<MediaController> = try {
        m.getActiveSessions(listenerComponent(c))
    } catch (_: SecurityException) {
        emptyList()
    }

    private fun setControllers(list: List<MediaController>) {
        controllers.forEach { runCatching { it.unregisterCallback(callback) } }
        controllers.clear()
        controllers.addAll(list)
        controllers.forEach { runCatching { it.registerCallback(callback, main) } }
        pick()
    }

    private fun pick() {
        val playing = controllers.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
        val keep = current?.let { cur -> controllers.firstOrNull { it.sessionToken == cur.sessionToken } }
        current = playing ?: keep ?: controllers.firstOrNull()
        publish()
    }

    private fun publish() {
        val c = current
        val ctx = appContext
        if (c == null || ctx == null) {
            sessionNow = null
            emit()
            return
        }
        val md = c.metadata
        val st = c.playbackState
        val title = md?.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: md?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE) ?: ""
        val artist = md?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: md?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE) ?: ""
        val bmp = md?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: md?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: md?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        val appName = runCatching {
            val pm = ctx.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(c.packageName, 0)).toString()
        }.getOrDefault(c.packageName)
        sessionNow = NowPlaying(
            title = title,
            artist = artist,
            appName = appName,
            packageName = c.packageName,
            art = runCatching { bmp?.asImageBitmap() }.getOrNull(),
            isPlaying = st?.state == PlaybackState.STATE_PLAYING,
            durationMs = md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L,
            positionMs = st?.position ?: 0L,
            positionUpdateTime = st?.lastPositionUpdateTime ?: SystemClock.elapsedRealtime(),
            speed = st?.playbackSpeed ?: 1f
        )
        emit()
    }

    // ---------- Respaldo: notificaciones y broadcasts (para ZLink / Android Auto) ----------

    private var sessionNow: NowPlaying? = null
    private var extNow: NowPlaying? = null

    /** Prioridad: sesión multimedia con datos → notificación/broadcast → sesión vacía. */
    private fun emit() {
        val s = sessionNow
        _now.value = if (s != null && (s.isPlaying || s.title.isNotBlank())) s else extNow ?: s
    }

    private val _diag = MutableStateFlow<List<String>>(emptyList())
    /** Últimos eventos vistos (para diagnosticar qué publica ZLink). */
    val diag: StateFlow<List<String>> = _diag

    private fun log(line: String) {
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        _diag.value = (listOf("$t  $line") + _diag.value).take(25)
    }

    fun sessionsSummary(): List<String> = controllers.map { c ->
        val st = when (c.playbackState?.state) {
            PlaybackState.STATE_PLAYING -> "reproduciendo"
            PlaybackState.STATE_PAUSED -> "pausa"
            PlaybackState.STATE_STOPPED -> "detenido"
            null -> "sin estado"
            else -> "estado ${c.playbackState?.state}"
        }
        val t = c.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "(sin título)"
        "${c.packageName} · $st · $t"
    }

    private val CAR_LINK_HINTS = listOf("zlink", "carplay", "androidauto", "android.auto", "carlink", "autokit", "tlink", "easyconn", "zjinnova")

    private fun appLabel(ctx: Context, pkg: String): String = runCatching {
        val pm = ctx.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    fun onNotification(ctx: Context, sbn: android.service.notification.StatusBarNotification, removed: Boolean) {
        val pkg = sbn.packageName ?: return
        if (pkg == ctx.packageName) return
        val n = sbn.notification ?: return
        val ex = n.extras
        val title = ex?.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
        val text = (ex?.getCharSequence(android.app.Notification.EXTRA_TEXT)
            ?: ex?.getCharSequence(android.app.Notification.EXTRA_SUB_TEXT))?.toString().orEmpty().trim()
        val isMedia = n.category == android.app.Notification.CATEGORY_TRANSPORT ||
            (ex?.containsKey(android.app.Notification.EXTRA_MEDIA_SESSION) == true)
        val isCarLink = CAR_LINK_HINTS.any { pkg.lowercase().contains(it) }
        if (isMedia || isCarLink) log((if (removed) "✕ notif " else "notif ") + "$pkg · \"$title\" · \"$text\"" + if (isMedia) " [media]" else "")
        if (!isMedia && !isCarLink) return
        if (removed) {
            if (extNow?.packageName == pkg) { extNow = null; main.post { emit() } }
            return
        }
        val label = appLabel(ctx, pkg)
        val looksLikeStatus = title.isBlank() || title.equals(label, true) ||
            listOf("conect", "connect", "running", "ejecut", "servicio", "service", "zlink").any { title.lowercase().contains(it) }
        if (!isMedia && (looksLikeStatus || text.isBlank())) return
        val art = runCatching {
            (n.getLargeIcon()?.loadDrawable(ctx) as? android.graphics.drawable.BitmapDrawable)?.bitmap?.asImageBitmap()
        }.getOrNull()
        extNow = NowPlaying(title, text, label, pkg, art, true, 0L, 0L, SystemClock.elapsedRealtime(), 1f)
        main.post { emit() }
    }

    private val META_ACTIONS = listOf(
        "com.android.music.metachanged", "com.android.music.playstatechanged",
        "com.spotify.music.metadatachanged", "com.spotify.music.playbackstatechanged",
        "com.maxmpz.audioplayer.TRACK_CHANGED", "com.maxmpz.audioplayer.STATUS_CHANGED",
        "com.sec.android.app.music.metachanged", "com.miui.player.metachanged",
        "com.htc.music.metachanged", "com.android.bluetooth.avrcp.metachanged",
        "android.bluetooth.avrcp-controller.profile.action.TRACK_EVENT",
        "com.zjinnova.zlink.metachanged", "com.syu.music.metachanged", "com.fyt.music.metachanged"
    )

    private var receiverRegistered = false
    private val metaReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val ex = intent.extras
            val keys = ex?.keySet()?.joinToString(",").orEmpty()
            fun str(vararg k: String) = k.firstNotNullOfOrNull { ex?.get(it)?.toString()?.takeIf { v -> v.isNotBlank() } }
            val title = str("track", "title", "TITLE", "trackName", "android.media.metadata.TITLE")
            val artist = str("artist", "ARTIST", "artistName", "android.media.metadata.ARTIST").orEmpty()
            log("broadcast ${intent.action} · \"${title ?: ""}\" · [$keys]")
            if (title.isNullOrBlank()) return
            val playing = ex?.get("playing") as? Boolean ?: ex?.get("isPlaying") as? Boolean ?: true
            val pkg = str("package", "packageName") ?: intent.action.orEmpty().substringBeforeLast('.')
            extNow = NowPlaying(title, artist, appLabel(context, pkg), pkg, null, playing, 0L, 0L, SystemClock.elapsedRealtime(), 1f)
            emit()
        }
    }

    private fun registerMetaReceiver(c: Context) {
        if (receiverRegistered) return
        val f = android.content.IntentFilter().apply { META_ACTIONS.forEach { addAction(it) } }
        runCatching {
            androidx.core.content.ContextCompat.registerReceiver(c, metaReceiver, f, androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
            receiverRegistered = true
        }
    }

    fun playPause() {
        val c = current ?: return
        if (c.playbackState?.state == PlaybackState.STATE_PLAYING) c.transportControls.pause()
        else c.transportControls.play()
    }

    fun next() {
        current?.transportControls?.skipToNext()
    }

    fun previous() {
        current?.transportControls?.skipToPrevious()
    }

    fun openCurrentApp(ctx: Context) {
        val pkg = current?.packageName ?: return
        val i = ctx.packageManager.getLaunchIntentForPackage(pkg) ?: return
        runCatching { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }
}

class MediaListenerService : NotificationListenerService() {
    override fun onNotificationPosted(sbn: android.service.notification.StatusBarNotification) {
        runCatching { MediaHub.onNotification(applicationContext, sbn, removed = false) }
    }

    override fun onNotificationRemoved(sbn: android.service.notification.StatusBarNotification) {
        runCatching { MediaHub.onNotification(applicationContext, sbn, removed = true) }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        runCatching { activeNotifications?.forEach { MediaHub.onNotification(applicationContext, it, removed = false) } }
        MediaHub.start(applicationContext)
    }
}
