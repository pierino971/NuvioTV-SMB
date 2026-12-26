package com.nuvio.tv.ui.screens.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.data.mediaserver.ServerConnection
import com.nuvio.tv.data.mediaserver.ServerException
import com.nuvio.tv.data.mediaserver.ServerFailure
import com.nuvio.tv.data.mediaserver.ServerProvider
import com.nuvio.tv.data.mediaserver.ServerRepository
import com.nuvio.tv.data.mediaserver.ServersUiState
import com.nuvio.tv.data.mediaserver.serverFailure
import com.nuvio.tv.data.mediaserver.smb.SmbFolderConfig
import com.nuvio.tv.data.mediaserver.smb.SmbIndexProgress
import com.nuvio.tv.data.mediaserver.smb.SmbIndexSummary
import com.nuvio.tv.data.mediaserver.smb.SmbProvider
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class ServerSignInState(
    val connecting: Boolean = false,
    val error: ServerFailure? = null
)

@HiltViewModel
class MediaServersViewModel @Inject constructor(
    private val repository: ServerRepository
) : ViewModel() {
    val uiState: StateFlow<ServersUiState> = repository.uiState

    val providers: List<ServerProvider>
        get() = repository.providers

    private val mutableSignIn = MutableStateFlow(ServerSignInState())
    val signIn: StateFlow<ServerSignInState> = mutableSignIn.asStateFlow()

    private val mutableRefreshing = MutableStateFlow<String?>(null)
    val refreshing: StateFlow<String?> = mutableRefreshing.asStateFlow()

    val plexSignIn: PlexSignInFlow by lazy { PlexSignInFlow(repository, viewModelScope) }
    /** Withdrawing an unused code and ending an unsaved sign-in still run after this screen is gone. */
    private val cleanupScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.IO) }

    val siloSignIn: SiloSignInFlow by lazy { SiloSignInFlow(repository, viewModelScope, cleanupScope) }
    val smbProvider: SmbProvider?
        get() = repository.providers.firstOrNull { it.id == SmbProvider.ID } as? SmbProvider

    private val _smbProgress = MutableStateFlow<Map<String, SmbIndexProgress>>(emptyMap())
    val smbProgress: StateFlow<Map<String, SmbIndexProgress>> = _smbProgress.asStateFlow()

    private val _smbSummaries = MutableStateFlow<Map<String, SmbIndexSummary>>(emptyMap())
    val smbSummaries: StateFlow<Map<String, SmbIndexSummary>> = _smbSummaries.asStateFlow()

    init {
        repository.ensureLoaded()
        smbProvider?.let { smb ->
            viewModelScope.launch { smb.progress.collect { _smbProgress.value = it } }
            viewModelScope.launch { smb.summaries.collect { _smbSummaries.value = it } }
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
            autoAddToSaved = false
        )
    }

    fun rescanSmb(connectionId: String, forceRebuildMetadata: Boolean, onDone: (Result<SmbIndexSummary>) -> Unit) {
        val smb = smbProvider ?: return
        if (mutableRefreshing.value != null) return
        mutableRefreshing.value = connectionId
        viewModelScope.launch {
            try {
                val summary = smb.reindex(
                    connectionId = connectionId,
                    forceRebuildMetadata = forceRebuildMetadata,
                    retryMissingMetadata = forceRebuildMetadata
                )
                onDone(Result.success(summary))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Throwable) {
                onDone(Result.failure(err))
            } finally {
                mutableRefreshing.value = null
            }
        }
    }

    fun setLibraryBrowseOnly(connectionId: String, libraryId: String, browseOnly: Boolean) {
        repository.setLibraryBrowseOnly(connectionId, libraryId, browseOnly)
        val smb = smbProvider ?: return
        viewModelScope.launch { smb.onConnectionStateChanged(connectionId) }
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
        viewModelScope.launch {
            try {
                repository.refreshLibraries(connectionId)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                onFailure(error.serverFailure())
            } finally {
                mutableRefreshing.value = null
            }
        }
    }

    fun setEnabled(connectionId: String, enabled: Boolean) = repository.setEnabled(connectionId, enabled)

    fun setCatalogMetadata(connectionId: String, enabled: Boolean) = repository.setCatalogMetadata(connectionId, enabled)

    fun setImportWatchState(connectionId: String, enabled: Boolean) = repository.setImportWatchState(connectionId, enabled)

    fun setLibrarySelected(connectionId: String, libraryId: String, selected: Boolean) =
        repository.setLibrarySelected(connectionId, libraryId, selected)

    fun remove(connectionId: String) = repository.remove(connectionId)

    override fun onCleared() {
        plexSignIn.close()
        siloSignIn.close()
    }
}
