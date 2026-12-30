package com.mediacontrol.remote

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.wear.tiles.TileService
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester
import com.mediacontrol.remote.data.CombinedMediaSource
import com.mediacontrol.remote.data.PhoneRelaySource
import com.mediacontrol.remote.data.UmoBridgeSessionService
import com.mediacontrol.remote.relay.RelayCommand
import com.mediacontrol.remote.tile.MediaComplicationService
import com.mediacontrol.remote.tile.MediaTileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private const val TAG = "MediaRemoteApp"
private const val SURFACE_THROTTLE_MS = 10_000L

class MediaRemoteApp : Application() {
    val phoneRelay: PhoneRelaySource by lazy { PhoneRelaySource(this) }
    val mediaSource: CombinedMediaSource by lazy { CombinedMediaSource(this, phoneRelay) }

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Live [MainActivity] instances and the bridge service; both touched on the main thread only. */
    var activityCount = 0
    var bridgeRunning = false

    /** The phone keeps relaying while anything here still shows its state. */
    fun unsubscribeIfIdle() {
        if (activityCount == 0 && !bridgeRunning) phoneRelay.sendCommand(RelayCommand.Unsubscribe)
    }

    /**
     * Starts the local MediaSession bridge. It stops itself once the session goes null, and
     * calling this on a running service only re-delivers onStartCommand.
     */
    fun startBridge() {
        try {
            ContextCompat.startForegroundService(this, Intent(this, UmoBridgeSessionService::class.java))
        } catch (e: IllegalStateException) {
            // Android 12+ refuses this from the background (e.g. a process woken by the
            // Tile); the next time the app is on screen starts it.
            Log.w(TAG, "Bridge not started: ${e.message}")
        }
    }

    override fun onCreate() {
        super.onCreate()
        // Default, not Main: this is the first touch of [mediaSource], and building the
        // relay stack (plus GMS/Tile lookups) on the main thread here costs first-frame
        // latency for work no one is waiting on.
        appScope.launch {
            mediaSource.activeSession.collect { session ->
                if (session != null) startBridge()
            }
        }
        // Tile + complication refresh on session change, at most one per 10s. Trailing edge:
        // a burst collapses into one refresh that shows the final state.
        appScope.launch {
            phoneRelay.awaitReady()
            var lastPushAt = 0L
            mediaSource.activeSession
                .map { Triple(it?.packageName, it?.title, it?.isPlaying) }
                .distinctUntilChanged()
                .collectLatest {
                    delay(lastPushAt + SURFACE_THROTTLE_MS - SystemClock.elapsedRealtime())
                    lastPushAt = SystemClock.elapsedRealtime()
                    refreshSurfaces()
                }
        }
    }

    private fun refreshSurfaces() {
        try {
            TileService.getUpdater(this).requestUpdate(MediaTileService::class.java)
        } catch (e: Exception) {
            // Tile not added; nothing to refresh.
        }
        try {
            ComplicationDataSourceUpdateRequester.create(
                this,
                ComponentName(this, MediaComplicationService::class.java),
            ).requestUpdateAll()
        } catch (e: Exception) {
            // Complication not active; nothing to refresh.
        }
    }
}
