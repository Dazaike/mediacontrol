package com.mediacontrol.remote.data

import android.graphics.Canvas
import androidx.core.content.res.ResourcesCompat
import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaMetadata
import android.media.session.MediaController as FrameworkController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.media.session.MediaSession
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import androidx.core.content.ContextCompat
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.mediacontrol.remote.service.MediaListenerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

import java.util.concurrent.Executor
import androidx.media3.common.Player
private const val PREFS_NAME = "media_remote_prefs"
private const val LAST_PACKAGE_KEY = "last_package"
private val Context.sessionPrefs by preferencesDataStore(PREFS_NAME)

/** Ranking input: one live framework session with a non-null playback state. */
data class SessionCandidate(
    val packageName: String,
    val appLabel: String,
    val isPlaying: Boolean,
    val updateTimeMs: Long,
    /** Paused or stopped, as opposed to playing or momentarily buffering. */
    val isIdle: Boolean = !isPlaying,
)

/** A player the user picked: it stays in control while apps that were already playing carry on. */
internal data class SelectionPin(
    val packageName: String,
    /** Apps that were playing when the pick was made; they do not take control back. */
    val ignored: Set<String>,
    val seen: Boolean = false,
)

/** Next pin state; null once another app starts playing or the picked app's session goes away. */
internal fun updatePin(pin: SelectionPin, candidates: List<SessionCandidate>): SelectionPin? {
    val present = candidates.any { it.packageName == pin.packageName }
    if (!present && pin.seen) return null
    val takenOver = candidates.any {
        it.isPlaying && it.packageName != pin.packageName && it.packageName !in pin.ignored
    }
    if (takenOver) return null
    // Buffering or skipping is not a stop, so a track change does not count as a new start.
    val notIdle = candidates.filterNot { it.isIdle }.mapTo(HashSet()) { it.packageName }
    return pin.copy(ignored = pin.ignored.intersect(notIdle), seen = pin.seen || present)
}

/**
 * Load-bearing ranking: (1) playing first, (2) newest position-update time,
 * (3) saved last-package preference, (4) alphabetical appLabel. Pure for testability.
 */
internal fun pickTopSession(
    candidates: List<SessionCandidate>,
    lastPackage: String?,
): SessionCandidate? {
    if (candidates.isEmpty()) return null
    return candidates.sortedWith(
        compareByDescending<SessionCandidate> { it.isPlaying }
            .thenByDescending { it.updateTimeMs }
            .thenBy { if (it.packageName == lastPackage) 0 else 1 }
            .thenBy { it.appLabel },
    ).first()
}

private suspend fun <T> ListenableFuture<T>.awaitCompat(executor: Executor): T =
    suspendCancellableCoroutine { cont ->
        addListener(
            {
                try {
                    if (!cont.isCompleted) cont.resume(get())
                } catch (e: Exception) {
                    if (!cont.isCompleted) cont.resumeWithException(e)
                }
            },
            executor,
        )
        cont.invokeOnCancellation { cancel(false) }
    }

/**
 * Discovers, ranks, and controls whichever media sessions are local to the device this
 * repository runs on. Used unmodified on both the watch (Step 1) and the phone (companion
 * relay source) — the only difference is which device's NotificationListenerService feeds it.
 */
class MediaRemoteRepository(private val appContext: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val sessionManager = appContext.getSystemService(MediaSessionManager::class.java)
    private val listenerComponent = ComponentName(appContext, MediaListenerService::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor by lazy { ContextCompat.getMainExecutor(appContext) }

    private val _activeSession = MutableStateFlow<ControlledSession?>(null)
    val activeSession: StateFlow<ControlledSession?> = _activeSession.asStateFlow()

    // Raw Media3 transport for the Queue screen (null for framework-only players).
    private val _player = MutableStateFlow<Player?>(null)
    val player: StateFlow<Player?> = _player.asStateFlow()

    // Every live session with a playback state; feeds the Players screen.
    private val _liveSessions = MutableStateFlow<List<SessionCandidate>>(emptyList())
    val liveSessions: StateFlow<List<SessionCandidate>> = _liveSessions.asStateFlow()

    // Custom actions (favourite, shuffle, ...) of the attached session, with rendered icons.
    private val _customActions = MutableStateFlow<List<SessionAction>>(emptyList())
    val customActions: StateFlow<List<SessionAction>> = _customActions.asStateFlow()
    private val actionIconCache = HashMap<String, ByteArray?>()

    private var attachedPackage: String? = null
    private var media3: MediaController? = null
    private var framework: FrameworkController? = null

    private val frameworkCallback = object : FrameworkController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            refreshSessions()
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            refreshSessions()
        }

        override fun onSessionDestroyed() {
            refreshSessions()
        }

        override fun onQueueChanged(queue: MutableList<MediaSession.QueueItem>?) {
            _queueRevision.value++
        }

        override fun onQueueTitleChanged(title: CharSequence?) {
            _queueRevision.value++
        }
    }

    // The queue changes without the session snapshot changing, so it needs its own signal.
    private val _queueRevision = MutableStateFlow(0)
    val queueRevision: StateFlow<Int> = _queueRevision.asStateFlow()

    val queue: List<QueueTrack>
        get() = try {
            framework?.queue?.mapNotNull { item ->
                val title = item.description.title?.toString()
                if (title.isNullOrEmpty()) null else {
                    val artist = item.description.subtitle?.toString()
                        ?: item.description.description?.toString()
                    QueueTrack(item.queueId, title, artist)
                }
            } ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }

    val queueTitle: String?
        get() = try {
            framework?.queueTitle?.toString()
        } catch (e: Exception) {
            null
        }

    suspend fun skipToQueueItem(queueId: Long): Boolean = dispatch { _, fw ->
        fw!!.transportControls.skipToQueueItem(queueId)
    }

    @Volatile
    private var cachedLastPackage: String? = null

    private val refreshMutex = Mutex()
    // Serialises attach/refresh: interleaved attaches could leave the Media3 controller of
    // one player paired with the framework controller of another.
    private val attachMutex = Mutex()
    private var pin: SelectionPin? = null
    @Volatile private var refreshQueued = false
    private var lastPublished: ControlledSession? = null
    private var lastPublishAt = 0L
    private var cachedArtBytes: ByteArray? = null
    private var cachedArtGen = -1
    private var cachedArtW = -1
    private var cachedArtH = -1

    init {
        scope.launch(Dispatchers.IO) { cachedLastPackage = readStoredPackage() }
    }

    fun refreshSessions() {
        refreshQueued = true
        scope.launch {
            if (!refreshMutex.tryLock()) return@launch
            try {
                while (true) {
                    refreshQueued = false
                    refreshInternal()
                    if (!refreshQueued) break
                    delay(200)
                }
            } finally {
                refreshMutex.unlock()
                if (refreshQueued) refreshSessions()
            }
        }
    }

    /** Optimistic: persists even when the package has no live session yet. */
    fun select(packageName: String) {
        scope.launch { attach(packageName) }
    }

    /**
     * Starts playback for [packageName] from any state, including a locked screen:
     * binds the app's media session service (no activity needed), then an explicit
     * media-button broadcast, and only then a launcher-intent start.
     */
    suspend fun playPackage(packageName: String): Boolean {
        attach(packageName)
        if (play()) return true
        sendMediaButtonPlay(packageName)
        if (awaitSession(packageName, 3_000)) {
            attach(packageName)
            if (play()) return true
        }
        launchApp(packageName)
        if (awaitSession(packageName, 8_000)) {
            attach(packageName)
            return play()
        }
        return false
    }

    /**
     * Makes [packageName] the controlled player *without* starting playback. When the
     * app has no live session yet there is nothing to control, so its activity is
     * launched — but no play command is ever sent, so the user decides when audio
     * starts. Contrast [playPackage], which deliberately forces playback.
     */
    suspend fun openPackage(packageName: String): Boolean {
        val playing = activeFrameworkControllers().map { it.toCandidate() }
            .filter { it.isPlaying && it.packageName != packageName }
            .mapTo(HashSet()) { it.packageName }
        pin = SelectionPin(packageName, playing)
        attach(packageName)
        if (activeFrameworkControllers().any { it.packageName == packageName }) return true
        launchApp(packageName)
        if (!awaitSession(packageName, 8_000)) {
            if (pin?.packageName == packageName) pin = null
            return false
        }
        attach(packageName)
        return true
    }

    /** Resumes whatever package was last selected; no-op when nothing was ever selected. */
    suspend fun resumeLast(): Boolean {
        // A command can wake the process before the init read of the preference finishes.
        val last = cachedLastPackage ?: readStoredPackage() ?: return false
        pin = null
        return playPackage(last)
    }

    private suspend fun awaitSession(packageName: String, timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) {
            var found = false
            while (!found) {
                delay(400)
                found = activeFrameworkControllers().any { it.packageName == packageName }
            }
            true
        } ?: false

    private fun sendMediaButtonPlay(packageName: String) {
        listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP).forEach { action ->
            try {
                appContext.sendBroadcast(
                    Intent(Intent.ACTION_MEDIA_BUTTON)
                        .setPackage(packageName)
                        .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(action, KeyEvent.KEYCODE_MEDIA_PLAY)),
                )
            } catch (e: Exception) {
                // Package has no media-button receiver; the launcher fallback still applies.
            }
        }
    }

    private fun launchApp(packageName: String) {
        try {
            val intent = appContext.packageManager.getLaunchIntentForPackage(packageName) ?: return
            appContext.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            // Blocked background launch; the bind/media-button paths already ran.
        }
    }

    fun saveLastPackage(packageName: String) {
        cachedLastPackage = packageName
        scope.launch(Dispatchers.IO) {
            try {
                appContext.sessionPrefs.edit { it[stringPreferencesKey(LAST_PACKAGE_KEY)] = packageName }
            } catch (e: Exception) {
                // Preference persistence is best-effort; ranking falls back gracefully.
            }
        }
    }

    fun readLastPackage(): String? = cachedLastPackage

    suspend fun play(): Boolean = dispatch { c3, fw ->
        if (c3 != null) c3.play() else fw!!.transportControls.play()
    }.also { if (it) emitPlaying(true) }

    suspend fun pause(): Boolean = dispatch { c3, fw ->
        if (c3 != null) c3.pause() else fw!!.transportControls.pause()
    }.also { if (it) emitPlaying(false) }

    suspend fun togglePlayPause(): Boolean {
        val playing = withContext(Dispatchers.Main.immediate) {
            media3?.takeIf { it.isConnected }?.isPlaying
                ?: _activeSession.value?.isPlaying
                ?: return@withContext null
        } ?: return false
        return if (playing) pause() else play()
    }

    suspend fun next(): Boolean = dispatch { c3, fw ->
        if (c3 != null) c3.seekToNext() else fw!!.transportControls.skipToNext()
    }

    suspend fun previous(): Boolean = dispatch { c3, fw ->
        if (c3 != null) c3.seekToPrevious() else fw!!.transportControls.skipToPrevious()
    }

    suspend fun seekTo(positionMs: Long): Boolean = dispatch { c3, fw ->
        if (c3 != null) c3.seekTo(positionMs) else fw!!.transportControls.seekTo(positionMs)
    }

    /** Fires the session's own custom action [id], passing along the extras it declared. */
    suspend fun runCustomAction(id: String): Boolean = dispatch { _, fw ->
        val controller = fw!!
        val action = controller.playbackState?.customActions?.firstOrNull { it.action == id }
        controller.transportControls.sendCustomAction(id, action?.extras)
    }

    private suspend fun dispatch(block: (MediaController?, FrameworkController?) -> Unit): Boolean =
        withContext(Dispatchers.Main.immediate) {
            val c3 = media3?.takeIf { it.isConnected }
            val fw = framework
            if (c3 == null && fw == null) return@withContext false
            try {
                block(c3, fw)
                true
            } catch (e: Exception) {
                false
            }
        }

    private suspend fun refreshInternal() = attachMutex.withLock {
        val live = activeFrameworkControllers().filter {
            try {
                it.playbackState != null
            } catch (e: Exception) {
                false
            }
        }
        val candidates = live.map { it.toCandidate() }
        pin = pin?.let { updatePin(it, candidates) }
        if (live.isEmpty()) {
            detach()
            return@withLock
        }
        _liveSessions.value = candidates
        // Non-null whenever sessions exist; pickTop only yields null for an empty list.
        val top = candidates.firstOrNull { it.packageName == pin?.packageName }
            ?: pickTopSession(candidates, cachedLastPackage)
            ?: return@withLock
        if (top.packageName == attachedPackage && framework != null) {
            publishSnapshot()
        } else {
            attachLocked(top.packageName, live)
        }
    }

    private suspend fun attach(packageName: String) = attachMutex.withLock {
        attachLocked(packageName, activeFrameworkControllers())
    }

    private suspend fun attachLocked(packageName: String, live: List<FrameworkController>) {
        releaseControllers()
        attachedPackage = packageName
        saveLastPackage(packageName)
        _liveSessions.value = live.map { it.toCandidate() }
        val fw = live.firstOrNull { it.packageName == packageName }
        if (fw != null) {
            framework = fw
            try {
                fw.registerCallback(frameworkCallback, mainHandler)
            } catch (e: Exception) {
                // Proceed unobserved; next event-driven refresh still converges.
            }
            // Publish before the Media3 connect so a switch never flashes "nothing playing".
            publishSnapshot()
        } else {
            _activeSession.value = null
            _customActions.value = emptyList()
        }
        media3 = tryConnectMedia3(packageName)
        _player.value = media3
    }

    private fun detach() {
        releaseControllers()
        attachedPackage = null
        _liveSessions.value = emptyList()
        _activeSession.value = null
        _customActions.value = emptyList()
    }

    private fun releaseControllers() {
        framework?.let {
            try {
                it.unregisterCallback(frameworkCallback)
            } catch (e: Exception) {
                // Already dead; nothing to unobserve.
            }
        }
        framework = null
        media3?.let {
            try {
                it.release()
            } catch (e: Exception) {
                // Release is best-effort during teardown/switch.
            }
        }
        media3 = null
        _player.value = null
        lastPublished = null
        lastPublishAt = 0L
        cachedArtBytes = null
        cachedArtGen = -1
        actionIconCache.clear()
    }

    private fun emitPlaying(playing: Boolean) {
        val current = _activeSession.value ?: return
        if (current.isPlaying == playing) return
        val now = SystemClock.elapsedRealtime()
        val elapsed = if (lastPublishAt == 0L) 0L else now - lastPublishAt
        val next = current.copy(
            isPlaying = playing,
            positionMs = interpolatePlaybackPosition(
                current.positionMs,
                current.isPlaying,
                elapsed,
                current.durationMs,
            ),
        )
        lastPublished = next
        lastPublishAt = now
        _activeSession.value = next
    }

    /**
     * Current playback position extrapolated from the controller's own clock. Unlike
     * [activeSession] this is exact between publishes (position-only ticks are dropped
     * there), so it is the lyrics clock source. Null when nothing is attached.
     */
    fun livePositionMs(): Long? {
        val session = _activeSession.value ?: return null
        val live = try {
            framework?.playbackState?.extrapolatedPosition()
        } catch (e: Exception) {
            null
        }
        if (live != null) return live
        val elapsed = if (lastPublishAt == 0L) 0L else SystemClock.elapsedRealtime() - lastPublishAt
        return interpolatePlaybackPosition(session.positionMs, session.isPlaying, elapsed, session.durationMs)
    }

    private fun updateCustomActions() {
        val next = try {
            val controller = framework
            val pkg = controller?.packageName
            controller?.playbackState?.customActions?.take(MAX_CUSTOM_ACTIONS)?.mapNotNull { a ->
                val id = a.action?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                SessionAction(id, a.name?.toString().orEmpty().ifEmpty { id }, pkg?.let { actionIcon(it, a.icon) })
            }
        } catch (e: Exception) {
            null
        } ?: emptyList()
        if (next != _customActions.value) _customActions.value = next
    }

    /**
     * Renders a session's action icon from the owning app's resources. Monochrome icons
     * (the norm for notification-style glyphs) are normalised to white so they read on the
     * watch's dark UI whatever colour the app drew them in; coloured icons pass through.
     */
    private fun actionIcon(pkg: String, resId: Int): ByteArray? {
        val key = "$pkg#$resId"
        if (actionIconCache.containsKey(key)) return actionIconCache[key]
        val bytes = try {
            val res = appContext.packageManager.getResourcesForApplication(pkg)
            val drawable = ResourcesCompat.getDrawable(res, resId, null) ?: return null
            val bmp = Bitmap.createBitmap(ACTION_ICON_PX, ACTION_ICON_PX, Bitmap.Config.ARGB_8888)
            drawable.setBounds(0, 0, ACTION_ICON_PX, ACTION_ICON_PX)
            drawable.draw(Canvas(bmp))
            val px = IntArray(ACTION_ICON_PX * ACTION_ICON_PX)
            bmp.getPixels(px, 0, ACTION_ICON_PX, 0, 0, ACTION_ICON_PX, ACTION_ICON_PX)
            val colourful = px.any { p ->
                val alpha = p ushr 24
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                alpha > 32 && maxOf(r, g, b) - minOf(r, g, b) > 40
            }
            if (!colourful) {
                for (i in px.indices) px[i] = (px[i] and 0xFF000000.toInt()) or 0x00FFFFFF
                bmp.setPixels(px, 0, ACTION_ICON_PX, 0, 0, ACTION_ICON_PX, ACTION_ICON_PX)
            }
            ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        } catch (e: Exception) {
            null
        }
        actionIconCache[key] = bytes
        return bytes
    }

    private fun publishSnapshot() {
        updateCustomActions()
        val snap = try {
            framework?.toSnapshot()
        } catch (e: Exception) {
            null
        }
        val now = SystemClock.elapsedRealtime()
        if (!shouldPublishSession(lastPublished, snap, now - lastPublishAt)) return
        lastPublished = snap
        lastPublishAt = now
        _activeSession.value = snap
    }

    private fun activeFrameworkControllers(): List<FrameworkController> =
        try {
            sessionManager.getActiveSessions(listenerComponent)
        } catch (e: SecurityException) {
            // Notification-listener access not granted yet; onboarding deep-links to settings.
            emptyList()
        } catch (e: Exception) {
            emptyList()
        }

    /**
     * Primary transport path: connect a Media3 controller to the package's session
     * service and drive it via the Player interface. Null when the package hosts no
     * Media3/MediaBrowser service (framework TransportControls covers those).
     */
    private suspend fun tryConnectMedia3(packageName: String): MediaController? {
        val component = resolveSessionService(packageName) ?: return null
        return try {
            val token = SessionToken(appContext, component)
            val future = MediaController.Builder(appContext, token).buildAsync()
            withTimeoutOrNull(2500) { future.awaitCompat(mainExecutor) }
        } catch (e: Exception) {
            null
        }
    }

    private fun resolveSessionService(packageName: String): ComponentName? {
        val pm = appContext.packageManager
        val actions = listOf(
            "androidx.media3.session.MediaSessionService",
            "android.media.browse.MediaBrowserService",
        )
        for (action in actions) {
            val intent = Intent(action).setPackage(packageName)
            val infos = if (Build.VERSION.SDK_INT >= 33) {
                pm.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentServices(intent, 0)
            }
            val service = infos.firstOrNull() ?: continue
            return ComponentName(packageName, service.serviceInfo.name)
        }
        return null
    }

    private suspend fun readStoredPackage(): String? =
        try {
            appContext.sessionPrefs.data
                .map { it[stringPreferencesKey(LAST_PACKAGE_KEY)] }
                .first()
        } catch (e: Exception) {
            null
        }

    @Suppress("DEPRECATION")
    private fun appLabelOf(packageName: String): String =
        try {
            val info = appContext.packageManager.getApplicationInfo(packageName, 0)
            appContext.packageManager.getApplicationLabel(info)?.toString() ?: packageName
        } catch (e: PackageManager.NameNotFoundException) {
            packageName
        }

    private fun FrameworkController.toCandidate(): SessionCandidate {
        val state = try {
            playbackState
        } catch (e: Exception) {
            null
        }
        return SessionCandidate(
            packageName = packageName,
            appLabel = appLabelOf(packageName),
            isPlaying = state?.state == PlaybackState.STATE_PLAYING,
            updateTimeMs = state?.lastPositionUpdateTime ?: 0L,
            isIdle = when (state?.state) {
                null,
                PlaybackState.STATE_NONE,
                PlaybackState.STATE_STOPPED,
                PlaybackState.STATE_PAUSED,
                PlaybackState.STATE_ERROR,
                -> true
                else -> false
            },
        )
    }

    private fun FrameworkController.toSnapshot(): ControlledSession {
        val pkg = packageName
        val md = try {
            metadata
        } catch (e: Exception) {
            null
        }
        val state = try {
            playbackState
        } catch (e: Exception) {
            null
        }
        val title = md?.getString(MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotEmpty() }
        val artist = md?.getString(MediaMetadata.METADATA_KEY_ARTIST)?.takeIf { it.isNotEmpty() }
        val artKey = md?.let {
            it.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)
                ?: it.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI)
        }
        val artworkUri = try {
            artKey?.let(Uri::parse)
        } catch (e: Exception) {
            null
        }
        val rawBitmap: Bitmap? = md?.let {
            it.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: it.getBitmap(MediaMetadata.METADATA_KEY_ART)
                ?: it.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
                ?: it.description?.iconBitmap
        }
        val artworkBytes: ByteArray? = try {
            rawBitmap?.let { raw ->
                val gen = raw.generationId
                if (gen == cachedArtGen && raw.width == cachedArtW && raw.height == cachedArtH) {
                    cachedArtBytes
                } else {
                    val scaled = scaleArtwork(raw)
                    val stream = ByteArrayOutputStream()
                    scaled.compress(Bitmap.CompressFormat.JPEG, 80, stream)
                    val bytes = stream.toByteArray()
                    cachedArtBytes = bytes
                    cachedArtGen = gen
                    cachedArtW = raw.width
                    cachedArtH = raw.height
                    bytes
                }
            }
        } catch (e: Exception) {
            null
        }
        val duration = md?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.takeIf { it > 0 } ?: 0L
        return ControlledSession(
            packageName = pkg,
            appLabel = appLabelOf(pkg),
            title = title,
            artist = artist,
            artworkUri = artworkUri,
            isPlaying = state?.state == PlaybackState.STATE_PLAYING,
            positionMs = state?.extrapolatedPosition() ?: 0L,
            durationMs = duration,
            volumeIgnoredHere = true,
            artworkBytes = artworkBytes,
        )
    }
}

private const val ArtworkMaxPx = 480
private const val MAX_CUSTOM_ACTIONS = 8
private const val ACTION_ICON_PX = 48

private fun scaleArtwork(raw: Bitmap): Bitmap {
    val maxDim = maxOf(raw.width, raw.height)
    if (maxDim <= ArtworkMaxPx) return raw
    val scale = ArtworkMaxPx.toFloat() / maxDim
    return Bitmap.createScaledBitmap(
        raw,
        (raw.width * scale).toInt().coerceAtLeast(1),
        (raw.height * scale).toInt().coerceAtLeast(1),
        true,
    )
}

private fun PlaybackState.extrapolatedPosition(): Long {
    val base = position
    if (state != PlaybackState.STATE_PLAYING) return base
    val updated = lastPositionUpdateTime
    if (updated <= 0L) return base
    val delta = SystemClock.elapsedRealtime() - updated
    if (delta <= 0L) return base
    val speed = playbackSpeed.takeIf { it > 0f } ?: 1f
    return (base + delta * speed).toLong()
}
