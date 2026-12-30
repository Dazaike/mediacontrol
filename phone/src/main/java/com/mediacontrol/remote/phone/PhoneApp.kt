package com.mediacontrol.remote.phone

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.content.pm.PackageManager
import android.media.AudioManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.android.gms.wearable.Asset
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import com.mediacontrol.remote.data.BluetoothAudioMonitor
import com.mediacontrol.remote.data.SessionAction
import com.mediacontrol.remote.data.MediaRemoteRepository
import com.mediacontrol.remote.data.RepoHost
import com.mediacontrol.remote.relay.RelayCommand
import com.mediacontrol.remote.relay.RelayProtocol
import com.mediacontrol.remote.soundcore.SoundcoreStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import java.io.ByteArrayOutputStream

private const val TAG = "PhoneCompanion"

/** Launcher icons are rendered at this size before crossing to the watch. */
private const val ICON_PX = 64

/** System broadcast for any stream volume change, including the phone's hardware keys. */
private const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"

/**
 * Headless relay: discovers/ranks/controls the phone's own local media sessions (via
 * the shared [MediaRemoteRepository]) and pushes state to the watch over the Wearable
 * Data Layer.
 */
class PhoneApp : Application(), RepoHost {

    override val repo: MediaRemoteRepository by lazy { MediaRemoteRepository(this) }
    val audio: AudioManager by lazy { getSystemService(AudioManager::class.java) }
    val btMonitor: BluetoothAudioMonitor by lazy { BluetoothAudioMonitor(this) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile private var lastPushKey: String? = null
    private var lastArtBytes: ByteArray? = null
    private var lastArtAsset: Asset? = null
    val soundcore: SoundcoreController by lazy { SoundcoreController(this, btMonitor) }
    val lyrics: LyricsService by lazy { LyricsService(this, repo, scope) }
    @Volatile private var soundcoreStatus = SoundcoreStatus(null, "")
    @Volatile private var lastAppsKey: String? = null
    @Volatile private var relayJob: Job? = null
    private val pushMutex = Mutex()

    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = pushState()
    }

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "PhoneApp created, refreshing sessions")
        repo.refreshSessions()
    }

    /** Starts pushing local state to the watch. Called whenever the watch (re)subscribes. */
    @Synchronized
    fun startRelay() {
        if (relayJob != null) {
            // The watch came back: it may hold a stale position, and a permission may
            // have been granted since the monitor started.
            lastPushKey = null
            btMonitor.start()
            pushState()
            return
        }
        Log.i(TAG, "startRelay: watch subscribed")
        val job = Job(scope.coroutineContext[Job])
        relayJob = job
        pushAppCatalog()
        btMonitor.start()
        ContextCompat.registerReceiver(
            this,
            volumeReceiver,
            IntentFilter(VOLUME_CHANGED_ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        scope.launch(job) {
            repo.activeSession.collect { session ->
                Log.d(TAG, "activeSession pkg=${session?.packageName} playing=${session?.isPlaying}")
                pushState()
            }
        }
        scope.launch(job) {
            btMonitor.state.collect { pushState() }
        }
        scope.launch(job) {
            repo.queueRevision.collect { pushState() }
        }
        scope.launch(job) {
            repo.liveSessions
                .map { live -> live.map { it.packageName to it.isPlaying } }
                .distinctUntilChanged()
                .collect { pushState() }
        }
        scope.launch(job) {
            repo.customActions.collect { pushActions(it) }
        }
    }

    /** Stops pushing state to the watch. Called when the watch unsubscribes. */
    @Synchronized
    fun stopRelay() {
        val job = relayJob ?: return
        Log.i(TAG, "stopRelay: watch unsubscribed")
        relayJob = null
        job.cancel()
        unregisterReceiver(volumeReceiver)
        btMonitor.stop()
        lyrics.setActive(false)
        lastPushKey = null
        lastAppsKey = null
    }

    /** Mirrors the session's custom actions (and their icons) to the watch. */
    private suspend fun pushActions(actions: List<SessionAction>) {
        try {
            val req = PutDataMapRequest.create(RelayProtocol.PATH_MEDIA_ACTIONS)
            req.dataMap.putStringArrayList(RelayProtocol.KEY_ACT_IDS, ArrayList(actions.map { it.id }))
            req.dataMap.putStringArrayList(RelayProtocol.KEY_ACT_LABELS, ArrayList(actions.map { it.label }))
            actions.forEachIndexed { i, a ->
                a.icon?.let { req.dataMap.putAsset(RelayProtocol.KEY_ACT_ICON_PREFIX + i, Asset.createFromBytes(it)) }
            }
            Wearable.getDataClient(this).putDataItem(req.asPutDataRequest().setUrgent()).await()
        } catch (e: Exception) {
            Log.e(TAG, "pushActions failed: ${e.message}")
        }
    }

    fun handleCommand(cmd: RelayCommand) {
        Log.i(TAG, "handleCommand: $cmd")
        scope.launch {
            when (cmd) {
                is RelayCommand.Subscribe -> startRelay()
                is RelayCommand.Unsubscribe -> stopRelay()
                is RelayCommand.Play ->
                    if (repo.activeSession.value == null) repo.resumeLast() else repo.play()
                is RelayCommand.Pause -> repo.pause()
                is RelayCommand.Toggle ->
                    if (repo.activeSession.value == null) repo.resumeLast() else repo.togglePlayPause()
                is RelayCommand.Next -> repo.next()
                is RelayCommand.Previous -> repo.previous()
                is RelayCommand.Seek -> repo.seekTo(cmd.posMs)
                is RelayCommand.Select -> {
                    // Picking a player only takes control of it; playback is never
                    // started here. Unattended resume lives behind the watch's
                    // auto-start toggle, which sends Play, not Select.
                    val attached = repo.openPackage(cmd.pkg)
                    Log.i(TAG, "openPackage ${cmd.pkg} attached=$attached")
                    pushState()
                }
                is RelayCommand.VolumeUp -> {
                    try {
                        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed VolumeUp: ${e.message}")
                    }
                    pushState()
                }
                is RelayCommand.VolumeDown -> {
                    try {
                        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed VolumeDown: ${e.message}")
                    }
                    pushState()
                }
                is RelayCommand.SetVolume -> {
                    try {
                        val clamped = cmd.volume.coerceIn(0, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
                        audio.setStreamVolume(AudioManager.STREAM_MUSIC, clamped, AudioManager.FLAG_SHOW_UI)
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed SetVolume: ${e.message}")
                    }
                    pushState()
                }
                is RelayCommand.SkipToQueueItem -> {
                    repo.skipToQueueItem(cmd.queueId)
                }
                is RelayCommand.Soundcore -> {
                    soundcoreStatus = soundcore.apply(cmd.mode)
                    Log.i(TAG, "soundcore ${cmd.mode} -> mode=${soundcoreStatus.mode} err=${soundcoreStatus.error}")
                    pushState()
                }
                is RelayCommand.RequestApps -> {
                    // Explicit refresh must republish even when the set is unchanged.
                    lastAppsKey = null
                    pushAppCatalog()
                }
                is RelayCommand.RequestLyrics -> lyrics.request(cmd.provider)
                is RelayCommand.LyricsActive -> lyrics.setActive(cmd.active)
                is RelayCommand.LyricsAck -> lyrics.onAck(cmd.stamp)
                is RelayCommand.RunAction -> {
                    val ok = repo.runCustomAction(cmd.id)
                    Log.i(TAG, "custom action ${cmd.id} ok=$ok")
                }
            }
        }
    }

    /**
     * Publishes every installed media-capable app so the watch can offer players that
     * hold no live session yet; [RelayProtocol.PATH_MEDIA_STATE] only ever carries
     * packages that are currently playing.
     */
    @Suppress("DEPRECATION")
    private fun pushAppCatalog() {
        scope.launch(Dispatchers.IO) {
            try {
                val pm = packageManager
                val pkgs = LinkedHashSet<String>()
                for (action in listOf(
                    "androidx.media3.session.MediaSessionService",
                    "android.media.browse.MediaBrowserService",
                )) {
                    pm.queryIntentServices(Intent(action), 0).forEach { pkgs += it.serviceInfo.packageName }
                }
                pm.queryIntentActivities(
                    Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MUSIC), 0,
                ).forEach { pkgs += it.activityInfo.packageName }

                val apps = pkgs
                    .filter { it != packageName && pm.getLaunchIntentForPackage(it) != null }
                    .map { it to appLabel(pm, it) }
                    .sortedBy { it.second.lowercase() }
                    .take(100)
                val key = apps.joinToString("|") { it.first }
                if (key == lastAppsKey) return@launch

                val request = PutDataMapRequest.create(RelayProtocol.PATH_MEDIA_APPS).apply {
                    dataMap.putStringArrayList(RelayProtocol.KEY_APP_PKGS, ArrayList(apps.map { it.first }))
                    dataMap.putStringArrayList(RelayProtocol.KEY_APP_LABELS, ArrayList(apps.map { it.second }))
                    dataMap.putLong(RelayProtocol.KEY_APPS_REV, System.currentTimeMillis())
                }.asPutDataRequest().setUrgent()
                Wearable.getDataClient(this@PhoneApp).putDataItem(request).await()
                Log.i(TAG, "pushed ${apps.size} media apps")

                val iconRequest = PutDataMapRequest.create(RelayProtocol.PATH_APP_ICONS).apply {
                    for ((pkg, _) in apps) {
                        iconBytes(pm, pkg)?.let { dataMap.putAsset(pkg, Asset.createFromBytes(it)) }
                    }
                    dataMap.putLong(RelayProtocol.KEY_ICONS_REV, System.currentTimeMillis())
                }.asPutDataRequest().setUrgent()
                Wearable.getDataClient(this@PhoneApp).putDataItem(iconRequest).await()
                Log.i(TAG, "pushed app icons")
                lastAppsKey = key
            } catch (e: Exception) {
                Log.e(TAG, "pushAppCatalog error: ${e.message}")
            }
        }
    }

    private fun appLabel(pm: PackageManager, pkg: String): String = try {
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) {
        pkg
    }

    /**
     * Launcher icon as a small PNG. Assets are transferred out of band, so they do not
     * count against the 100 KB DataItem limit — but they are still per-app payloads,
     * hence 64px.
     */
    private fun iconBytes(pm: PackageManager, pkg: String): ByteArray? = try {
        val drawable = pm.getApplicationIcon(pkg)
        val bitmap = Bitmap.createBitmap(ICON_PX, ICON_PX, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, ICON_PX, ICON_PX)
        drawable.draw(Canvas(bitmap))
        ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }
    } catch (e: Exception) {
        null
    }

    fun pushState() {
        scope.launch(Dispatchers.IO) {
            // Serialised, and reading the newest state inside the lock, so a slow older
            // push can never land after a newer one.
            pushMutex.withLock { publishState() }
        }
    }

    private suspend fun publishState() {
        try {
            val session = repo.activeSession.value
            val currentVol = try { audio.getStreamVolume(AudioManager.STREAM_MUSIC) } catch (e: Exception) { 0 }
            val maxVol = try { audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) } catch (e: Exception) { 15 }
            val queueList = repo.queue.take(50)
            val queueTitles = ArrayList(queueList.map { it.title })
            val queueArtists = ArrayList(queueList.map { it.artist ?: "" })
            val queueIds = queueList.map { it.queueId }.toLongArray()
            val qTitle = repo.queueTitle ?: "Queue"

            val liveList = repo.liveSessions.value.take(30)
            val livePkgs = ArrayList(liveList.map { it.packageName })
            val liveLabels = ArrayList(liveList.map { it.appLabel })
            val livePlaying = ArrayList(liveList.map { if (it.isPlaying) 1 else 0 })

            val btState = btMonitor.state.value
            val artBytes = session?.artworkBytes
            val key = buildString {
                append(session?.packageName).append('|')
                append(session?.title).append('|')
                append(session?.artist).append('|')
                append(session?.isPlaying).append('|')
                append(session?.durationMs).append('|')
                append(session?.positionMs).append('|')
                append(currentVol).append('/').append(maxVol).append('|')
                append(qTitle).append('|').append(queueIds.contentHashCode()).append('|')
                append(queueTitles.hashCode()).append('|').append(queueArtists.hashCode()).append('|')
                append(livePkgs).append('|').append(livePlaying).append('|')
                append(btState.deviceName).append('|').append(btState.connected).append('|')
                append(artBytes?.contentHashCode() ?: 0).append('|')
                append(soundcoreStatus.mode?.name ?: "").append('|')
                append(soundcoreStatus.error)
            }
            if (key == lastPushKey) return

            // The snapshot's position dates from when it was published (position-only
            // ticks are dropped), so send where playback actually is right now.
            val positionMs = session?.let { s ->
                val live = repo.livePositionMs() ?: s.positionMs
                if (s.durationMs > 0) live.coerceIn(0L, s.durationMs) else live
            } ?: 0L

            val putRequest = PutDataMapRequest.create(RelayProtocol.PATH_MEDIA_STATE).apply {
                dataMap.putBoolean(RelayProtocol.KEY_HAS_SESSION, session != null)
                dataMap.putString(RelayProtocol.KEY_PKG, session?.packageName ?: "")
                dataMap.putString(RelayProtocol.KEY_TITLE, session?.title ?: session?.appLabel ?: "")
                dataMap.putString(RelayProtocol.KEY_ARTIST, session?.artist ?: "")
                dataMap.putBoolean(RelayProtocol.KEY_PLAYING, session?.isPlaying ?: false)
                dataMap.putLong(RelayProtocol.KEY_POS, positionMs)
                dataMap.putLong(RelayProtocol.KEY_DUR, session?.durationMs ?: 0L)
                dataMap.putInt(RelayProtocol.KEY_VOLUME, currentVol)
                dataMap.putInt(RelayProtocol.KEY_MAX_VOLUME, maxVol)
                dataMap.putStringArrayList(RelayProtocol.KEY_QUEUE, queueTitles)
                dataMap.putStringArrayList(RelayProtocol.KEY_QUEUE_ARTISTS, queueArtists)
                dataMap.putLongArray(RelayProtocol.KEY_QUEUE_IDS, queueIds)
                dataMap.putString(RelayProtocol.KEY_QUEUE_TITLE, qTitle)
                dataMap.putString(RelayProtocol.KEY_BT_DEVICE, btState.deviceName ?: "")
                dataMap.putBoolean(RelayProtocol.KEY_BT_CONNECTED, btState.connected)
                dataMap.putStringArrayList(RelayProtocol.KEY_LIVE_PKGS, livePkgs)
                dataMap.putStringArrayList(RelayProtocol.KEY_LIVE_LABELS, liveLabels)
                dataMap.putIntegerArrayList(RelayProtocol.KEY_LIVE_PLAYING, livePlaying)
                dataMap.putString(RelayProtocol.KEY_SOUNDCORE_MODE, soundcoreStatus.mode?.name ?: "")
                dataMap.putString(RelayProtocol.KEY_SOUNDCORE_ERROR, soundcoreStatus.error)
                artAssetFor(artBytes)?.let { asset ->
                    dataMap.putAsset(RelayProtocol.KEY_ART_ASSET, asset)
                }
            }.asPutDataRequest().setUrgent()

            Wearable.getDataClient(this).putDataItem(putRequest).await()
            lastPushKey = key
        } catch (e: Exception) {
            Log.e(TAG, "pushState error: ${e.message}", e)
        }
    }

    private fun artAssetFor(bytes: ByteArray?): Asset? {
        if (bytes == null) {
            lastArtBytes = null
            lastArtAsset = null
            return null
        }
        val cached = lastArtAsset
        if (cached != null && (bytes === lastArtBytes || lastArtBytes?.contentEquals(bytes) == true)) {
            return cached
        }
        val asset = Asset.createFromBytes(bytes)
        lastArtBytes = bytes
        lastArtAsset = asset
        return asset
    }
}
