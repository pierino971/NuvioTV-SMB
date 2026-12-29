package com.nuvio.tv.ui.screens.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.data.local.LocalMetadataSettingsDataStore
import com.nuvio.tv.data.mediaserver.ServerRepository
import com.nuvio.tv.domain.model.LocalMetadataMode
import com.nuvio.tv.domain.model.LocalMetadataSettings
import com.nuvio.tv.domain.repository.MetaRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@HiltViewModel
class LocalMetadataSettingsViewModel @Inject constructor(
    private val dataStore: LocalMetadataSettingsDataStore,
    private val serverRepository: ServerRepository,
    private val metaRepository: MetaRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(LocalMetadataSettingsUiState())
    val uiState: StateFlow<LocalMetadataSettingsUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            dataStore.settings.collectLatest { settings ->
                _uiState.update { it.fromSettings(settings) }
            }
        }
    }

    fun onEvent(event: LocalMetadataSettingsEvent) {
        when (event) {
            is LocalMetadataSettingsEvent.SetMode -> viewModelScope.launch {
                dataStore.setMode(event.mode)
                metaRepository.clearCache()
                serverRepository.notifyIndexUpdated()
            }

            is LocalMetadataSettingsEvent.TogglePreferLocalArtwork -> viewModelScope.launch {
                dataStore.setPreferLocalArtwork(event.enabled)
                metaRepository.clearCache()
                serverRepository.notifyIndexUpdated()
            }

            is LocalMetadataSettingsEvent.ToggleShowSourceBadge -> viewModelScope.launch {
                dataStore.setShowSourceBadge(event.enabled)
            }
        }
    }
}

data class LocalMetadataSettingsUiState(
    val mode: LocalMetadataMode = LocalMetadataMode.LOCAL_FIRST,
    val preferLocalArtwork: Boolean = true,
    val showSourceBadge: Boolean = true
) {
    fun fromSettings(settings: LocalMetadataSettings): LocalMetadataSettingsUiState = copy(
        mode = settings.mode,
        preferLocalArtwork = settings.preferLocalArtwork,
        showSourceBadge = settings.showSourceBadge
    )
}

sealed class LocalMetadataSettingsEvent {
    data class SetMode(val mode: LocalMetadataMode) : LocalMetadataSettingsEvent()
    data class TogglePreferLocalArtwork(val enabled: Boolean) : LocalMetadataSettingsEvent()
    data class ToggleShowSourceBadge(val enabled: Boolean) : LocalMetadataSettingsEvent()
}
