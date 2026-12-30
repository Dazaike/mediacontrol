package com.mediacontrol.remote.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.mediacontrol.remote.data.CombinedMediaSource
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Volume control for the phone companion: controls the phone's music stream volume
 * over the Wearable Data Layer.
 */
class VolumeViewModel(private val mediaSource: CombinedMediaSource) : ViewModel() {

    private val localVolume = MutableStateFlow<Int?>(null)

    val volume: StateFlow<Int> = combine(mediaSource.volume, localVolume) { remote, local ->
        local ?: remote
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), mediaSource.volume.value)

    val maxVolume: StateFlow<Int> = mediaSource.maxVolume
    val available: Boolean = true

    private var releaseJob: Job? = null

    fun setVolume(value: Int) {
        holdLocal(value)
        mediaSource.setVolume(value)
    }

    fun nudge(steps: Int) {
        val max = maxVolume.value.coerceAtLeast(1)
        holdLocal((volume.value + steps).coerceIn(0, max))
        mediaSource.nudgeVolume(steps)
    }

    /** Shows [value] until the phone has had time to echo it, then follows the phone again. */
    private fun holdLocal(value: Int) {
        localVolume.value = value
        releaseJob?.cancel()
        releaseJob = viewModelScope.launch {
            delay(1_500)
            localVolume.value = null
        }
    }
}

class VolumeViewModelFactory(
    private val mediaSource: CombinedMediaSource,
) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(VolumeViewModel::class.java)) {
            @Suppress("UNCHECKED_CAST")
            return VolumeViewModel(mediaSource) as T
        }
        throw IllegalArgumentException("Unknown ViewModel: $modelClass")
    }
}
