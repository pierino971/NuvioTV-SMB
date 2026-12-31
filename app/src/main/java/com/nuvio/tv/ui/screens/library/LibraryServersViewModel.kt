package com.nuvio.tv.ui.screens.library

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.R
import com.nuvio.tv.core.diagnostics.AppDiagnostics
import com.nuvio.tv.core.memory.AppMemoryPressure
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.LibraryPreferences
import com.nuvio.tv.data.mediaserver.ServerCatalog
import com.nuvio.tv.data.mediaserver.ServerFailure
import com.nuvio.tv.data.mediaserver.ServerLibraryAutoSaver
import com.nuvio.tv.data.mediaserver.ServerLibraryRef
import com.nuvio.tv.data.mediaserver.ServerMatcher
import com.nuvio.tv.data.mediaserver.ServerRepository
import com.nuvio.tv.data.mediaserver.ServersUiState
import com.nuvio.tv.data.mediaserver.serverFailure
import com.nuvio.tv.data.mediaserver.smb.SmbIndexProgress
import com.nuvio.tv.data.mediaserver.smb.SmbProvider
import com.nuvio.tv.domain.model.CatalogRow
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class LibraryServerShelf(
    val key: String,
    val title: String,
    val row: CatalogRow? = null,
    val failure: ServerFailure? = null
)

@HiltViewModel
class LibraryServersViewModel @Inject constructor(
    private val serverCatalog: ServerCatalog,
    private val repository: ServerRepository,
    private val serverMatcher: ServerMatcher,
    private val libraryPreferences: LibraryPreferences,
    private val serverLibraryAutoSaver: ServerLibraryAutoSaver,
    private val profileManager: ProfileManager,
    @ApplicationContext private val context: Context
) : ViewModel() {
    val servers: StateFlow<ServersUiState> = repository.uiState
    private val _shelves = MutableStateFlow<List<LibraryServerShelf>?>(null)
    val shelves: StateFlow<List<LibraryServerShelf>?> = _shelves.asStateFlow()
    private val _browseFolders = MutableStateFlow<List<ServerLibraryRef>>(emptyList())
    val browseFolders: StateFlow<List<ServerLibraryRef>> = _browseFolders.asStateFlow()

    private val smbProvider: SmbProvider?
        get() = repository.providers.firstOrNull { it.id == SmbProvider.ID } as? SmbProvider

    val smbProgress: StateFlow<Map<String, SmbIndexProgress>> =
        smbProvider?.progress ?: MutableStateFlow(emptyMap())

    private val _isUpdatingLibrary = MutableStateFlow(false)
    val isUpdatingLibrary: StateFlow<Boolean> = _isUpdatingLibrary.asStateFlow()

    private val _isCleaningLibrary = MutableStateFlow(false)
    val isCleaningLibrary: StateFlow<Boolean> = _isCleaningLibrary.asStateFlow()

    private var loadJob: Job? = null
    private var updateLibraryJob: Job? = null
    private val userRequestedStop = AtomicBoolean(false)
    private var loadedRevision: Int? = null
    var focusedShelfKey: String? = null
        private set
    val focusedIndexes = mutableMapOf<String, Int>()

    init {
        viewModelScope.launch {
            servers.map { it.revision }.distinctUntilChanged().collect {
                _browseFolders.value = serverCatalog.browseOnlyLibraries()
                if (_shelves.value != null) {
                    load()
                }
            }
        }
    }

    fun onItemFocused(shelfKey: String, index: Int) {
        focusedShelfKey = shelfKey
        focusedIndexes[shelfKey] = index
    }

    fun load() {
        val revision = servers.value.revision
        if (loadedRevision == revision && _shelves.value != null) return
        loadedRevision = revision
        _browseFolders.value = serverCatalog.browseOnlyLibraries()
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            _shelves.value = coroutineScope {
                serverCatalog.libraries().map { ref -> async { shelf(ref) } }.awaitAll()
            }
        }
    }

    fun stopLibraryUpdate() {
        if (!_isUpdatingLibrary.value) return
        userRequestedStop.set(true)
        updateLibraryJob?.cancel()
        smbProvider?.cancelActiveScans()
    }

    fun updateLibrary(
        pullSaved: suspend () -> Unit,
        isCloudEnabled: () -> Boolean,
        refreshCloud: suspend () -> Unit,
        onComplete: (message: String, isError: Boolean) -> Unit,
    ) {
        if (_isUpdatingLibrary.value || _isCleaningLibrary.value) return
        _isUpdatingLibrary.value = true
        userRequestedStop.set(false)
        AppMemoryPressure.trimNow(aggressive = AppMemoryPressure.isConstrainedHeap())
        val profileId = profileManager.activeProfileId.value
        updateLibraryJob = viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    updateAllLibrarySources(
                        pullSaved = pullSaved,
                        isCloudEnabled = isCloudEnabled,
                        refreshCloud = refreshCloud,
                        enabledServers = repository::enabledConnections,
                        latestConnection = repository::connection,
                        refreshServerLibraries = repository::refreshLibraries,
                        reindexSmb = { id -> smbProvider?.reindex(id, retryMissingMetadata = true) },
                        syncServerToSaved = { id -> serverLibraryAutoSaver.syncConnectionToSaved(id, profileId) },
                        notifyServersUpdated = repository::notifyIndexUpdated,
                        onAfterServer = { AppMemoryPressure.trimIfPressured() },
                    )
                }
                val msg = if (result.failedSources > 0) {
                    context.getString(R.string.library_update_partial, result.failedSources)
                } else {
                    context.getString(R.string.library_update_done)
                }
                onComplete(msg, result.failedSources > 0)
            } catch (cancelled: CancellationException) {
                if (userRequestedStop.compareAndSet(true, false)) {
                    withContext(NonCancellable) {
                        repository.notifyIndexUpdated()
                    }
                    onComplete(context.getString(R.string.library_update_stopped), false)
                } else {
                    throw cancelled
                }
            } catch (err: Throwable) {
                AppDiagnostics.recordError(
                    "LibraryScreen",
                    "Update library failed: ${err.message}",
                    err,
                )
                val detail = AppDiagnostics.userMessageFor(err, "Unknown error")
                onComplete(context.getString(R.string.library_update_failed, detail), true)
            } finally {
                updateLibraryJob = null
                userRequestedStop.set(false)
                _isUpdatingLibrary.value = false
            }
        }
    }

    fun cleanLibrary(
        onComplete: (message: String, isError: Boolean) -> Unit,
    ) {
        if (_isUpdatingLibrary.value || _isCleaningLibrary.value) return
        _isCleaningLibrary.value = true
        val profileId = profileManager.activeProfileId.value
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    com.nuvio.tv.ui.screens.library.cleanLibrary(
                        enabledServers = repository::enabledConnections,
                        pruneOrphanedSavedServerItems = { predicate ->
                            libraryPreferences.pruneServerItems(predicate, profileId)
                        },
                        cleanSmbProvider = { connections ->
                            smbProvider?.cleanStaleData(connections) ?: 0
                        },
                        clearServerMatcher = serverMatcher::clear,
                        notifyServersUpdated = repository::notifyIndexUpdated,
                        pruneStaleActiveServerItems = { connections ->
                            val smb = smbProvider ?: return@cleanLibrary 0
                            var pruned = 0
                            for (conn in connections) {
                                if (conn.providerId != SmbProvider.ID) continue
                                if (profileManager.activeProfileId.value != profileId) break
                                val activeIdentities = smb.activeSavedIdentities(conn) ?: continue
                                pruned += libraryPreferences.pruneOrphanedServerItemsForConnection(
                                    connectionId = conn.id,
                                    activeIdentities = activeIdentities,
                                    profileId = profileId,
                                )
                            }
                            pruned
                        },
                    )
                }
                val msg = when {
                    result.totalCleaned == 0 -> context.getString(R.string.library_clean_empty)
                    result.totalCleaned == 1 -> context.getString(R.string.library_clean_done_one)
                    else -> context.getString(R.string.library_clean_done_many, result.totalCleaned)
                }
                onComplete(msg, false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Throwable) {
                AppDiagnostics.recordError(
                    "LibraryScreen",
                    "Clean library failed: ${err.message}",
                    err,
                )
                val detail = AppDiagnostics.userMessageFor(err, "Unknown error")
                onComplete(context.getString(R.string.library_clean_failed, detail), true)
            } finally {
                _isCleaningLibrary.value = false
            }
        }
    }

    private suspend fun shelf(ref: ServerLibraryRef): LibraryServerShelf {
        val key = "${ref.connection.id}:${ref.library.id}"
        return try {
            LibraryServerShelf(key, ref.title, row = serverCatalog.row(ref.connection.id, ref.library.id))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            LibraryServerShelf(key, ref.title, failure = error.serverFailure())
        } catch (oom: OutOfMemoryError) {
            AppDiagnostics.recordError(
                "LibraryServersViewModel",
                "Out of memory loading shelf ${ref.title}",
                oom
            )
            LibraryServerShelf(key, ref.title, failure = oom.serverFailure())
        }
    }
}
