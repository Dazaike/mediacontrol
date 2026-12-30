package com.mediacontrol.remote.ui

import android.os.SystemClock
import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.mediacontrol.remote.data.AutoStartRepository
import com.mediacontrol.remote.data.CombinedMediaSource
import com.mediacontrol.remote.data.SessionAction
import com.mediacontrol.remote.data.ControlledSession
import com.mediacontrol.remote.data.PendingLaunch
import com.mediacontrol.remote.data.btStatusLine
import com.mediacontrol.remote.data.nextBanner
import com.mediacontrol.remote.soundcore.SoundcoreMode
import com.mediacontrol.remote.soundcore.SoundcoreStatus
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface NowPlayingUiState {
    data object Loading : NowPlayingUiState

    data object NoSession : NowPlayingUiState

    data class Ready(
        val session: ControlledSession,
        val showQueueUnavailableHint: Boolean = false,
    ) : NowPlayingUiState
}

@Stable
class NowPlayingViewModel(
    private val mediaSource: CombinedMediaSource,
    private val autoStartRepo: AutoStartRepository,
) : ViewModel() {

    val uiState: StateFlow<NowPlayingUiState> = mediaSource.activeSession
        .map { session ->
            if (session == null) NowPlayingUiState.NoSession
            else NowPlayingUiState.Ready(session)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), NowPlayingUiState.Loading)

    val artworkBytes: StateFlow<ByteArray?> = mediaSource.artworkBytes

    val sessionActions: StateFlow<List<SessionAction>> = mediaSource.sessionActions

    fun runAction(id: String) = mediaSource.runAction(id)

    val pendingLaunch: StateFlow<PendingLaunch?> = mediaSource.pendingLaunch

    private val localVolume = MutableStateFlow<Int?>(null)
    val volume: StateFlow<Int> = combine(mediaSource.volume, localVolume) { remote, local -> local ?: remote }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), mediaSource.volume.value)
    val maxVolume: StateFlow<Int> = mediaSource.maxVolume

    private val _volumeVisible = MutableStateFlow(false)
    val volumeVisible: StateFlow<Boolean> = _volumeVisible.asStateFlow()
    private var volumeHideJob: Job? = null

    fun nudgeVolume(steps: Int) {
        val max = maxVolume.value.coerceAtLeast(1)
        // Read the sources directly: [volume] stops updating while nothing collects it.
        val next = ((localVolume.value ?: mediaSource.volume.value) + steps).coerceIn(0, max)
        localVolume.value = next
        mediaSource.setVolume(next)
        _volumeVisible.value = true
        volumeHideJob?.cancel()
        volumeHideJob = viewModelScope.launch {
            delay(1_500)
            _volumeVisible.value = false
            localVolume.value = null
        }
    }

    val soundcore: StateFlow<SoundcoreStatus> = mediaSource.soundcore

    fun setSoundcoreMode(mode: SoundcoreMode) {
        mediaSource.soundcoreMode(mode)
    }

    private var rotaryAccum = 0f

    /**
     * Returns true when a volume step was actually applied (caller fires haptics).
     *
     * The rotary reports scroll pixels, where a clockwise turn scrolls a list *down*
     * and so comes through positive. Volume has the opposite convention — clockwise
     * means louder — hence the negated step.
     */
    fun onRotary(pixels: Float, stepPx: Float): Boolean {
        rotaryAccum += pixels
        val steps = (rotaryAccum / stepPx).toInt()
        if (steps == 0) return false
        rotaryAccum -= steps * stepPx
        nudgeVolume(-steps)
        return true
    }

    val statusLine: StateFlow<String> = mediaSource.btAudioState
        .map { btStatusLine(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), btStatusLine(mediaSource.btAudioState.value))

    private val _banner = MutableStateFlow<Pair<String, String>?>(null)
    val banner: StateFlow<Pair<String, String>?> = _banner.asStateFlow()

    fun dismissBanner() {
        _banner.value = null
    }

    val autoStart: StateFlow<Boolean> = autoStartRepo.enabled

    fun setAutoStart(enabled: Boolean) {
        autoStartRepo.setEnabled(enabled)
    }

    /** Icon bytes for a phone package, or null until the catalog lands. */
    suspend fun appIcon(packageName: String): ByteArray? = mediaSource.appIcon(packageName)

    init {
        mediaSource.refreshSessions()
        viewModelScope.launch {
            var prevConnected: Boolean? = null
            var prevPlaying = false
            var pausedAt = 0L
            combine(mediaSource.activeSession, mediaSource.btAudioState) { session, btState ->
                Triple(session?.isPlaying == true, btState.connected, _banner.value)
            }.collect { (playing, connected, current) ->
                val now = SystemClock.elapsedRealtime()
                if (prevPlaying && !playing) pausedAt = now
                prevPlaying = playing
                val prev = prevConnected
                prevConnected = connected
                // Cold start already-disconnected is a baseline, not a transition.
                if (prev == null) return@collect
                // The phone pauses as the headset drops, often reporting the pause first.
                val wasPlaying = playing || (pausedAt > 0 && now - pausedAt < BT_PAUSE_WINDOW_MS)
                _banner.value = nextBanner(prev, connected, wasPlaying, current)
            }
        }
    }

    private var lastAutoStartAt = 0L

    /** Asks the phone to resume its last player, at most once per cooldown. */
    fun autoStartNow() {
        val now = SystemClock.elapsedRealtime()
        if (lastAutoStartAt != 0L && now - lastAutoStartAt < AUTO_START_COOLDOWN_MS) return
        lastAutoStartAt = now
        viewModelScope.launch { mediaSource.play() }
    }

    fun toggle() {
        viewModelScope.launch { mediaSource.togglePlayPause() }
    }

    fun previous() {
        viewModelScope.launch { mediaSource.previous() }
    }

    fun next() {
        viewModelScope.launch { mediaSource.next() }
    }

    fun seekTo(positionMs: Long) {
        viewModelScope.launch { mediaSource.seekTo(positionMs) }
    }
}

private const val AUTO_START_COOLDOWN_MS = 30_000L
private const val BT_PAUSE_WINDOW_MS = 3_000L

class NowPlayingViewModelFactory(
    private val mediaSource: CombinedMediaSource,
    private val autoStartRepo: AutoStartRepository,
) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(NowPlayingViewModel::class.java)) {
            @Suppress("UNCHECKED_CAST")
            return NowPlayingViewModel(mediaSource, autoStartRepo) as T
        }
        throw IllegalArgumentException("Unknown ViewModel: $modelClass")
    }
}
