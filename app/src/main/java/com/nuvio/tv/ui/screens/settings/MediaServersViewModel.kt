package com.nuvio.tv.ui.screens.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.core.diagnostics.AppDiagnostics
import com.nuvio.tv.core.memory.AppMemoryPressure
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.mediaserver.ServerConnection
import com.nuvio.tv.domain.model.FavoriteBrowseFolderRef
import com.nuvio.tv.data.mediaserver.ServerException
import com.nuvio.tv.data.mediaserver.ServerFailure
import com.nuvio.tv.data.mediaserver.ServerLibrary
import com.nuvio.tv.data.mediaserver.ServerLibraryAutoSaver
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import com.nuvio.tv.data.mediaserver.ServerProvider
import com.nuvio.tv.data.mediaserver.ServerRepository
import com.nuvio.tv.data.mediaserver.ServersUiState
import com.nuvio.tv.data.mediaserver.serverFailure
import com.nuvio.tv.data.mediaserver.smb.SmbExcludedEntry
import com.nuvio.tv.data.mediaserver.smb.SmbFileEntry
import com.nuvio.tv.data.mediaserver.smb.SmbFolderConfig
import com.nuvio.tv.data.mediaserver.smb.SmbIndexProgress
import com.nuvio.tv.data.mediaserver.smb.SmbIndexSummary
import com.nuvio.tv.data.mediaserver.smb.SmbProvider
import com.nuvio.tv.data.mediaserver.smb.normalizeSmbRelativePath
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ServerSignInState(
    val connecting: Boolean = false,
    val error: ServerFailure? = null
)

enum class ServerRefreshOperation {
    REFRESH_LIBRARIES,
    RESCAN_INCREMENTAL,
    RESCAN_FORCE_REBUILD
}

@HiltViewModel
class MediaServersViewModel @Inject constructor(
    private val repository: ServerRepository,
    private val serverLibraryAutoSaver: ServerLibraryAutoSaver,
    private val layoutPreferenceDataStore: LayoutPreferenceDataStore
) : ViewModel() {
    val uiState: StateFlow<ServersUiState> = repository.uiState

    val providers: List<ServerProvider>
        get() = repository.providers

    private val mutableSignIn = MutableStateFlow(ServerSignInState())
    val signIn: StateFlow<ServerSignInState> = mutableSignIn.asStateFlow()

    private val mutableRefreshing = MutableStateFlow<String?>(null)
    val refreshing: StateFlow<String?> = mutableRefreshing.asStateFlow()

    val plexSignIn: PlexSignInFlow by lazy {
        PlexSignInFlow(
            repository = repository,
            scope = viewModelScope,
            onConnectionSaved = { serverLibraryAutoSaver.scheduleSync(it.id) }
        )
    }
    /** Withdrawing an unused code and ending an unsaved sign-in still run after this screen is gone. */
    private val cleanupScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.IO) }

    val siloSignIn: SiloSignInFlow by lazy {
        SiloSignInFlow(
            repository = repository,
            scope = viewModelScope,
            cleanup = cleanupScope,
            onConnectionSaved = { serverLibraryAutoSaver.scheduleSync(it.id) }
        )
    }
    val smbProvider: SmbProvider?
        get() = repository.providers.firstOrNull { it.id == SmbProvider.ID } as? SmbProvider

    private val _smbProgress = MutableStateFlow<Map<String, SmbIndexProgress>>(emptyMap())
    val smbProgress: StateFlow<Map<String, SmbIndexProgress>> = _smbProgress.asStateFlow()

    private val _smbSummaries = MutableStateFlow<Map<String, SmbIndexSummary>>(emptyMap())
    val smbSummaries: StateFlow<Map<String, SmbIndexSummary>> = _smbSummaries.asStateFlow()

    private val _favoriteBrowseFolder = MutableStateFlow<FavoriteBrowseFolderRef?>(null)
    val favoriteBrowseFolder: StateFlow<FavoriteBrowseFolderRef?> = _favoriteBrowseFolder.asStateFlow()

    private val _activeRefreshOp = MutableStateFlow<ServerRefreshOperation?>(null)
    val activeRefreshOp: StateFlow<ServerRefreshOperation?> = _activeRefreshOp.asStateFlow()

    private val _activeLibraryScanId = MutableStateFlow<String?>(null)
    val activeLibraryScanId: StateFlow<String?> = _activeLibraryScanId.asStateFlow()

    private val _excludedItems = MutableStateFlow<Map<String, List<SmbExcludedEntry>>>(emptyMap())
    internal val excludedItems: StateFlow<Map<String, List<SmbExcludedEntry>>> = _excludedItems.asStateFlow()

    private var rescanJob: Job? = null
    private val userRequestedStop = AtomicBoolean(false)

    init {
        repository.ensureLoaded()
        viewModelScope.launch {
            layoutPreferenceDataStore.favoriteBrowseFolder.collect { _favoriteBrowseFolder.value = it }
        }
        smbProvider?.let { smb ->
            viewModelScope.launch { smb.progress.collect { _smbProgress.value = it } }
            viewModelScope.launch { smb.summaries.collect { _smbSummaries.value = it } }
        }
    }

    fun ensureSmbSummaryLoaded(connectionId: String) {
        if (_smbSummaries.value.containsKey(connectionId)) return
        val smb = smbProvider ?: return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { smb.indexSummary(connectionId) }
        }
    }

    fun loadExcludedItems(connectionId: String) {
        val smb = smbProvider ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val items = try {
                smb.excludedItems(connectionId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                emptyList()
            }
            _excludedItems.update { it + (connectionId to items) }
        }
    }

    fun restoreExcludedItem(connectionId: String, itemId: String, onDone: (Boolean) -> Unit = {}) {
        val smb = smbProvider ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val ok = try {
                smb.restoreExcludedItem(connectionId, itemId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                false
            }
            val updated = try {
                smb.excludedItems(connectionId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                emptyList()
            }
            _excludedItems.update { it + (connectionId to updated) }
            withContext(Dispatchers.Main) { onDone(ok) }
        }
    }

    fun restoreAllExcludedItems(connectionId: String, onDone: (Int) -> Unit = {}) {
        val smb = smbProvider ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val count = try {
                smb.restoreAllExcludedItems(connectionId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                0
            }
            val updated = try {
                smb.excludedItems(connectionId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                emptyList()
            }
            _excludedItems.update { it + (connectionId to updated) }
            withContext(Dispatchers.Main) { onDone(count) }
        }
    }

    fun pinHomeDirectory(
        connectionId: String,
        libraryId: String,
        title: String,
        serverName: String,
        relativePath: String? = null,
        openAsCatalog: Boolean = false
    ) {
        val cleanRel = relativePath?.takeIf { it.isNotBlank() }?.let(::normalizeSmbRelativePath)
        val ref = FavoriteBrowseFolderRef(
            connectionId = connectionId,
            libraryId = libraryId,
            title = title,
            serverName = serverName,
            relativePath = cleanRel,
            openAsCatalog = openAsCatalog && cleanRel == null && libraryId.isNotBlank()
        )
        viewModelScope.launch {
            layoutPreferenceDataStore.setFavoriteBrowseFolder(ref)
        }
    }

    fun clearFavoriteBrowseFolder() {
        viewModelScope.launch {
            layoutPreferenceDataStore.setFavoriteBrowseFolder(null)
        }
    }

    fun toggleFavoriteBrowseFolder(
        connectionId: String,
        libraryId: String,
        libraryName: String,
        serverName: String,
        relativePath: String? = null,
        openAsCatalog: Boolean = false
    ) {
        val current = _favoriteBrowseFolder.value
        val cleanRel = relativePath?.takeIf { it.isNotBlank() }?.let(::normalizeSmbRelativePath)
        val currentRel = current?.relativePath?.takeIf { it.isNotBlank() }
        val sameTarget = current != null &&
            current.connectionId == connectionId &&
            current.libraryId.equals(libraryId, ignoreCase = true) &&
            (if (currentRel == null && cleanRel == null) true else currentRel.equals(cleanRel, ignoreCase = true))
        val next = if (sameTarget) {
            null
        } else {
            FavoriteBrowseFolderRef(
                connectionId = connectionId,
                libraryId = libraryId,
                title = libraryName,
                serverName = serverName,
                relativePath = cleanRel,
                openAsCatalog = openAsCatalog && cleanRel == null && libraryId.isNotBlank()
            )
        }
        viewModelScope.launch {
            layoutPreferenceDataStore.setFavoriteBrowseFolder(next)
        }
    }

    internal suspend fun connectSmb(
        provider: SmbProvider,
        address: String,
        username: String,
        password: String,
        domain: String,
        guest: Boolean,
        displayName: String,
        customFolders: List<SmbFolderConfig>
    ): ServerConnection = repository.connect(provider) {
        provider.signIn(
            address = address,
            username = username,
            password = password,
            domain = domain,
            guest = guest,
            displayName = displayName,
            customFolders = customFolders,
            autoAddToSaved = true
        )
    }.also { connection ->
        serverLibraryAutoSaver.scheduleSync(connection.id)
    }

    internal suspend fun listSmbSubfolders(connectionId: String, relativePath: String): List<SmbFileEntry> {
        val smb = smbProvider ?: throw ServerException(ServerFailure.UNSUPPORTED)
        return smb.listSubfolders(connectionId, relativePath)
    }

    fun setLibraryKind(connectionId: String, libraryId: String, kind: ServerMediaKind) {
        updateConnectionLibraries(connectionId) { connection ->
            connection.libraries.map { lib ->
                if (lib.id == libraryId) lib.copy(kind = kind) else lib
            }
        }
    }

    internal fun replaceSmbLibraryWithSubfolders(
        connectionId: String,
        parentLibraryId: String,
        subfolders: List<SmbFolderConfig>
    ) {
        val normalizedParent = normalizeSmbRelativePath(parentLibraryId).lowercase()
        val replacement = subfolders.map { folder ->
            val path = normalizeSmbRelativePath(folder.path)
            ServerLibrary(
                id = path,
                name = folder.name.ifBlank { path.substringAfterLast('/') },
                kind = folder.kind,
                selected = folder.selected && !folder.browseOnly,
                browseOnly = folder.browseOnly
            )
        }.distinctBy { it.id.lowercase() }
        if (replacement.isEmpty()) return

        updateConnectionLibraries(connectionId, smbOnly = true) { connection ->
            val replacementIds = replacement.mapTo(mutableSetOf()) { it.id.lowercase() }
            buildList {
                var inserted = false
                for (lib in connection.libraries) {
                    val libId = normalizeSmbRelativePath(lib.id).lowercase()
                    if (libId == normalizedParent) {
                        if (!inserted) {
                            addAll(replacement)
                            inserted = true
                        }
                    } else if (libId !in replacementIds) {
                        add(lib)
                    }
                }
                if (!inserted) addAll(replacement)
            }
        }
    }

    private fun updateConnectionLibraries(
        connectionId: String,
        smbOnly: Boolean = false,
        transform: (ServerConnection) -> List<ServerLibrary>
    ) {
        val smb = smbProvider
        var isSmbConnection = false
        repository.updateConnectionAndToken(connectionId) { connection, token ->
            if (smbOnly && (smb == null || connection.providerId != SmbProvider.ID)) {
                return@updateConnectionAndToken connection to null
            }
            val updatedLibraries = transform(connection)
            val updatedConnection = connection.copy(libraries = updatedLibraries)
            isSmbConnection = connection.providerId == SmbProvider.ID
            val updatedToken = if (smb != null && isSmbConnection && token != null) {
                runCatching { smb.rewriteTokenWithLibraries(token, updatedLibraries) }.getOrNull()
            } else {
                null
            }
            updatedConnection to updatedToken
        }
        if (smb != null && isSmbConnection) {
            viewModelScope.launch { smb.onConnectionStateChanged(connectionId) }
        }
    }

    fun stopRescanSmb(connectionId: String? = null) {
        val op = _activeRefreshOp.value
        val activeConnectionId = mutableRefreshing.value
        if (activeConnectionId == null ||
            (connectionId != null && activeConnectionId != connectionId) ||
            (op != ServerRefreshOperation.RESCAN_INCREMENTAL && op != ServerRefreshOperation.RESCAN_FORCE_REBUILD)
        ) {
            return
        }
        userRequestedStop.set(true)
        rescanJob?.cancel()
        smbProvider?.cancelActiveScans(connectionId)
    }

    fun rescanSmb(
        connectionId: String,
        forceRebuildMetadata: Boolean,
        onDone: (Result<SmbIndexSummary>) -> Unit,
        onStopped: () -> Unit = {}
    ) {
        val smb = smbProvider ?: return
        if (mutableRefreshing.value != null) return
        mutableRefreshing.value = connectionId
        _activeRefreshOp.value = if (forceRebuildMetadata) {
            ServerRefreshOperation.RESCAN_FORCE_REBUILD
        } else {
            ServerRefreshOperation.RESCAN_INCREMENTAL
        }
        userRequestedStop.set(false)
        AppMemoryPressure.trimNow(aggressive = false, excludeConnectionId = connectionId)
        rescanJob = viewModelScope.launch {
            try {
                val summary = smb.reindex(
                    connectionId = connectionId,
                    forceRebuildMetadata = forceRebuildMetadata,
                    retryMissingMetadata = true
                )
                try {
                    serverLibraryAutoSaver.syncConnectionToSaved(connectionId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (err: Throwable) {
                    AppDiagnostics.recordError("ServerAutoSave", "Failed to auto-save after SMB rescan", err)
                }
                onDone(Result.success(summary))
            } catch (cancelled: CancellationException) {
                if (userRequestedStop.compareAndSet(true, false)) {
                    withContext(NonCancellable) {
                        repository.notifyIndexUpdated()
                    }
                    onStopped()
                } else {
                    throw cancelled
                }
            } catch (err: Throwable) {
                onDone(Result.failure(err))
            } finally {
                rescanJob = null
                userRequestedStop.set(false)
                _activeRefreshOp.value = null
                mutableRefreshing.value = null
            }
        }
    }

    fun rescanSmbLibrary(
        connectionId: String,
        libraryId: String,
        onDone: (Result<Int>) -> Unit,
        onStopped: () -> Unit = {}
    ) {
        val smb = smbProvider ?: return
        if (mutableRefreshing.value != null) return
        mutableRefreshing.value = connectionId
        _activeLibraryScanId.value = libraryId
        _activeRefreshOp.value = ServerRefreshOperation.RESCAN_INCREMENTAL
        userRequestedStop.set(false)
        AppMemoryPressure.trimNow(aggressive = false, excludeConnectionId = connectionId)
        rescanJob = viewModelScope.launch {
            try {
                smb.reindexLibrary(
                    connectionId = connectionId,
                    libraryId = libraryId,
                    forceRebuildMetadata = false,
                    retryMissingMetadata = true
                )
                val added = try {
                    serverLibraryAutoSaver.syncLibraryToSaved(connectionId, libraryId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (err: Throwable) {
                    AppDiagnostics.recordError("ServerAutoSave", "Failed to auto-save after library scan", err)
                    0
                }
                repository.notifyIndexUpdated()
                onDone(Result.success(added))
            } catch (cancelled: CancellationException) {
                if (userRequestedStop.compareAndSet(true, false)) {
                    withContext(NonCancellable) { repository.notifyIndexUpdated() }
                    onStopped()
                } else {
                    throw cancelled
                }
            } catch (err: Throwable) {
                onDone(Result.failure(err))
            } finally {
                rescanJob = null
                userRequestedStop.set(false)
                _activeLibraryScanId.value = null
                _activeRefreshOp.value = null
                mutableRefreshing.value = null
            }
        }
    }

    fun setLibraryBrowseOnly(connectionId: String, libraryId: String, browseOnly: Boolean) {
        updateConnectionLibraries(connectionId) { connection ->
            val toggled = connection.libraries.map { lib ->
                if (lib.id.equals(libraryId, ignoreCase = true)) {
                    lib.copy(browseOnly = browseOnly, selected = !browseOnly)
                } else {
                    lib
                }
            }
            if (!browseOnly) {
                repository.provider(connection)?.updateLibrarySelection(toggled, libraryId, true) ?: toggled
            } else {
                toggled
            }
        }
    }

    fun provider(connection: ServerConnection): ServerProvider? = repository.provider(connection)

    fun resetSignIn() {
        mutableSignIn.value = ServerSignInState()
    }

    fun connect(
        provider: ServerProvider,
        address: String,
        username: String,
        password: String,
        onConnected: (ServerConnection) -> Unit
    ) {
        if (mutableSignIn.value.connecting) return
        mutableSignIn.value = ServerSignInState(connecting = true)
        viewModelScope.launch {
            try {
                val connection = repository.connect(provider, address, username.trim(), password)
                serverLibraryAutoSaver.scheduleSync(connection.id)
                mutableSignIn.value = ServerSignInState()
                onConnected(connection)
            } catch (error: CancellationException) {
                mutableSignIn.value = ServerSignInState()
                throw error
            } catch (error: ServerException) {
                mutableSignIn.value = ServerSignInState(error = error.failure)
            } catch (_: Exception) {
                mutableSignIn.value = ServerSignInState(error = ServerFailure.FAILED)
            }
        }
    }

    fun refreshLibraries(connectionId: String, onFailure: (ServerFailure) -> Unit) {
        if (mutableRefreshing.value != null) return
        mutableRefreshing.value = connectionId
        _activeRefreshOp.value = ServerRefreshOperation.REFRESH_LIBRARIES
        viewModelScope.launch {
            try {
                repository.refreshLibraries(connectionId)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                onFailure(error.serverFailure())
            } finally {
                _activeRefreshOp.value = null
                mutableRefreshing.value = null
            }
        }
    }

    fun setEnabled(connectionId: String, enabled: Boolean) = repository.setEnabled(connectionId, enabled)

    fun setCatalogMetadata(connectionId: String, enabled: Boolean) = repository.setCatalogMetadata(connectionId, enabled)

    fun setImportWatchState(connectionId: String, enabled: Boolean) = repository.setImportWatchState(connectionId, enabled)

    fun setLibrarySelected(connectionId: String, libraryId: String, selected: Boolean) {
        updateConnectionLibraries(connectionId) { connection ->
            val target = connection.libraries.firstOrNull { it.id.equals(libraryId, ignoreCase = true) }
            if (target?.browseOnly == true) {
                connection.libraries
            } else {
                repository.provider(connection)?.updateLibrarySelection(connection.libraries, libraryId, selected)
                    ?: connection.libraries.map {
                        if (it.id.equals(libraryId, ignoreCase = true)) it.copy(selected = selected) else it
                    }
            }
        }
    }

    fun remove(connectionId: String) {
        if (_favoriteBrowseFolder.value?.connectionId == connectionId) {
            viewModelScope.launch { layoutPreferenceDataStore.setFavoriteBrowseFolder(null) }
        }
        repository.remove(connectionId)
    }

    override fun onCleared() {
        plexSignIn.close()
        siloSignIn.close()
    }
}
