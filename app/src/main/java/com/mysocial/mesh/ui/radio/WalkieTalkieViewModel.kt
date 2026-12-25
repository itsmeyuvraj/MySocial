package com.mysocial.mesh.ui.radio

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mysocial.mesh.data.MeshRepository
import com.mysocial.mesh.emergency.EmergencyChannels
import com.mysocial.mesh.model.PttVoiceBurstPayload
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class WalkieTalkieViewModel(
    private val repository: MeshRepository
) : ViewModel() {

    val isRecording: StateFlow<Boolean> = repository.pttWalkieTalkieManager?.isRecording
        ?: MutableStateFlow(false)

    val isPlaying: StateFlow<Boolean> = repository.pttWalkieTalkieManager?.isPlaying
        ?: MutableStateFlow(false)

    val lastReceivedBurst: StateFlow<PttVoiceBurstPayload?> = repository.pttWalkieTalkieManager?.lastReceivedBurst
        ?: MutableStateFlow(null)

    val recordingError: StateFlow<String?> = repository.pttWalkieTalkieManager?.recordingError
        ?: MutableStateFlow(null)

    val audioLevel: StateFlow<Float> = repository.pttWalkieTalkieManager?.audioLevel
        ?: MutableStateFlow(0f)

    private val _selectedChannel = MutableStateFlow(
        repository.pttWalkieTalkieManager?.selectedChannel?.value ?: EmergencyChannels.DEFAULT_CHANNEL
    )
    val selectedChannel: StateFlow<String> = _selectedChannel.asStateFlow()

    private val _channelFilter = MutableStateFlow<String?>(null)
    val channelFilter: StateFlow<String?> = _channelFilter.asStateFlow()

    fun setChannel(channel: String) {
        _selectedChannel.value = channel
        repository.pttWalkieTalkieManager?.setChannel(channel)
    }

    fun setChannelFilter(channel: String?) {
        _channelFilter.value = channel
    }

    fun clearRecordingError() {
        repository.pttWalkieTalkieManager?.clearRecordingError()
    }

    val discoveredPeersCount: StateFlow<Int> = repository.discoveredPeers
        .map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val currentAuthorId: String = repository.cryptoManager.authorId

    /**
     * Unfiltered stream of all recent PTT voice transmissions (local and remote).
     */
    val voiceBursts: StateFlow<List<PttVoiceBurstPayload>> = repository.observePttVoiceBursts()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * Transmissions filtered by [channelFilter] (null = show all channels).
     */
    val filteredVoiceBursts: StateFlow<List<PttVoiceBurstPayload>> = combine(
        voiceBursts,
        _channelFilter
    ) { bursts, filter ->
        if (filter == null) bursts else bursts.filter { it.channel == filter }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun startPtt() {
        val manager = repository.pttWalkieTalkieManager ?: return
        manager.setChannel(_selectedChannel.value)
        manager.startRecording()
    }

    fun stopPtt() {
        val manager = repository.pttWalkieTalkieManager ?: return
        viewModelScope.launch {
            val name = repository.syncEngine.myDisplayName.ifBlank { "Responder" }
            manager.stopAndBroadcast(displayName = name, channel = _selectedChannel.value)
        }
    }

    fun refreshProfileName() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val p = repository.database.profileDao().getProfile(repository.cryptoManager.authorId)
            if (p != null && p.displayName.isNotBlank()) {
                repository.syncEngine.myDisplayName = p.displayName
            }
        }
    }

    fun replayBurst(burst: PttVoiceBurstPayload) {
        repository.pttWalkieTalkieManager?.playVoiceBurst(burst, forceReplay = true)
    }

    fun deleteBurst(burstId: String) {
        viewModelScope.launch {
            repository.deletePttVoiceBurst(burstId)
        }
    }

    fun clearAllVoices() {
        viewModelScope.launch {
            repository.clearAllPttVoiceBursts()
        }
    }
}
