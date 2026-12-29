package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.domain.model.LocalMetadataConfigHolder
import com.nuvio.tv.domain.model.LocalMetadataMode
import com.nuvio.tv.domain.model.LocalMetadataSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
@OptIn(ExperimentalCoroutinesApi::class)
class LocalMetadataSettingsDataStore @Inject constructor(
    private val factory: ProfileDataStoreFactory,
    private val profileManager: ProfileManager
) {
    companion object {
        private const val FEATURE = "local_metadata_settings"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun store(profileId: Int = profileManager.activeProfileId.value) =
        factory.get(profileId, FEATURE)

    private val modeKey = stringPreferencesKey("local_metadata_mode")
    private val preferLocalArtworkKey = booleanPreferencesKey("local_metadata_prefer_artwork")
    private val showSourceBadgeKey = booleanPreferencesKey("local_metadata_show_badge")

    val settings: StateFlow<LocalMetadataSettings> = profileManager.activeProfileId.flatMapLatest { pid ->
        factory.get(pid, FEATURE).data.map { prefs ->
            val resolvedMode = prefs[modeKey]
                ?.let { raw -> runCatching { LocalMetadataMode.valueOf(raw) }.getOrNull() }
                ?: LocalMetadataMode.LOCAL_FIRST
            val resolved = LocalMetadataSettings(
                mode = resolvedMode,
                preferLocalArtwork = prefs[preferLocalArtworkKey] ?: true,
                showSourceBadge = prefs[showSourceBadgeKey] ?: true
            )
            LocalMetadataConfigHolder.update(resolved)
            resolved
        }
    }.stateIn(scope, SharingStarted.Eagerly, LocalMetadataSettings())

    suspend fun setMode(mode: LocalMetadataMode) {
        LocalMetadataConfigHolder.update(LocalMetadataConfigHolder.current().copy(mode = mode))
        store().edit { it[modeKey] = mode.name }
    }

    suspend fun setPreferLocalArtwork(enabled: Boolean) {
        LocalMetadataConfigHolder.update(LocalMetadataConfigHolder.current().copy(preferLocalArtwork = enabled))
        store().edit { it[preferLocalArtworkKey] = enabled }
    }

    suspend fun setShowSourceBadge(enabled: Boolean) {
        LocalMetadataConfigHolder.update(LocalMetadataConfigHolder.current().copy(showSourceBadge = enabled))
        store().edit { it[showSourceBadgeKey] = enabled }
    }
}
