package com.nuvio.tv.domain.model

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

@Immutable
enum class MetadataSource {
    LOCAL,
    LOCAL_TMDB,
    TMDB,
    FILENAME
}

@Immutable
enum class LocalMetadataMode {
    LOCAL_FIRST,
    LOCAL_ONLY,
    TMDB_FIRST
}

@Immutable
data class LocalMetadataSettings(
    val mode: LocalMetadataMode = LocalMetadataMode.LOCAL_FIRST,
    val preferLocalArtwork: Boolean = true,
    val showSourceBadge: Boolean = true
) {
    fun policyKey(): String = "${mode.name}:${if (preferLocalArtwork) 1 else 0}"
}

object LocalMetadataConfigHolder {
    private val revisionCounter = AtomicLong(0L)
    private val _settings = MutableStateFlow(LocalMetadataSettings())
    val settings: StateFlow<LocalMetadataSettings> = _settings.asStateFlow()

    @Volatile
    private var snapshot: LocalMetadataSettings = LocalMetadataSettings()

    val mode: LocalMetadataMode
        get() = snapshot.mode

    val preferLocalArtwork: Boolean
        get() = snapshot.preferLocalArtwork

    val showSourceBadge: Boolean
        get() = snapshot.showSourceBadge

    val configRevision: Long
        get() = revisionCounter.get()

    fun current(): LocalMetadataSettings = snapshot

    @Synchronized
    fun update(next: LocalMetadataSettings) {
        val prev = snapshot
        val dataPolicyChanged = prev.mode != next.mode ||
            prev.preferLocalArtwork != next.preferLocalArtwork
        snapshot = next
        _settings.value = next
        if (dataPolicyChanged) {
            revisionCounter.incrementAndGet()
        }
    }

    @Synchronized
    internal fun resetForTest() {
        val defaults = LocalMetadataSettings()
        snapshot = defaults
        _settings.value = defaults
        revisionCounter.set(0L)
    }
}
