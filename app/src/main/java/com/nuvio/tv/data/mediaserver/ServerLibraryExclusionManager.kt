package com.nuvio.tv.data.mediaserver

import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.LibraryPreferences
import com.nuvio.tv.data.mediaserver.smb.SmbProvider
import com.nuvio.tv.domain.repository.LibraryRepository
import com.nuvio.tv.domain.repository.MetaRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

/**
 * Removes media-server entries ONLY from Nuvio's library (Saved Library + SMB indexed library
 * + persisted exclusion list) so rescans never re-add them. NEVER deletes or modifies files on disk.
 */
@Singleton
class ServerLibraryExclusionManager @Inject constructor(
    private val serverRepository: ServerRepository,
    private val libraryRepository: LibraryRepository,
    private val libraryPreferences: LibraryPreferences,
    private val metaRepository: MetaRepository,
    private val serverMatcher: ServerMatcher,
    private val profileManager: ProfileManager,
) {
    suspend fun removeFromLibraryOnly(
        itemId: String,
        itemType: String,
        explicitRefs: List<ServerItemRef> = emptyList(),
    ): Boolean {
        val profileId = profileManager.activeProfileId.value
        val smbProvider = serverRepository.providers.firstOrNull { it.id == SmbProvider.ID } as? SmbProvider
            ?: SmbProvider.sharedOrNull

        val refsToExclude = linkedSetOf<ServerItemRef>()
        ServerItemRef.parse(itemId)?.let(refsToExclude::add)
        refsToExclude.addAll(explicitRefs)

        if (refsToExclude.isEmpty() && !ServerItemRef.isServerId(itemId)) {
            val matchRequest = serverMatcher.request(itemType, itemId, season = null, episode = null)
                ?: serverMatcher.titleRequest(itemType, itemId)
            if (matchRequest != null) {
                for (connection in serverRepository.enabledConnections()) {
                    if (!serverMatcher.supports(connection, matchRequest.kind)) continue
                    val matched = try {
                        if (matchRequest.season != null && matchRequest.episode != null) {
                            serverMatcher.match(connection, matchRequest, forceRefresh = false)
                        } else {
                            serverMatcher.matchTitle(connection, matchRequest, forceRefresh = false)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Throwable) {
                        emptyList()
                    }
                    matched.filterTo(refsToExclude) { it.connectionId.isNotBlank() && it.itemId.isNotBlank() }
                }
            }
        }

        val candidateTypes = linkedSetOf(
            itemType,
            if (itemType.equals("tv", ignoreCase = true) || itemType.equals("series", ignoreCase = true)) "series" else "movie",
        )

        var excludedAny = false
        for (ref in refsToExclude) {
            val conn = serverRepository.connection(ref.connectionId, profileId)
            val isSmb = conn?.providerId == SmbProvider.ID || (conn == null && smbProvider != null)
            if (isSmb && smbProvider != null) {
                val entry = smbProvider.excludeItemFromLibrary(ref.connectionId, ref.itemId)
                if (entry != null) {
                    excludedAny = true
                }
            }
            val encodedRef = ref.encode()
            for (type in candidateTypes) {
                val existed = try {
                    libraryPreferences.containsItem(encodedRef, type, profileId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    false
                }
                if (existed) {
                    try {
                        libraryPreferences.removeItem(encodedRef, type, profileId)
                        excludedAny = true
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Throwable) {
                    }
                }
            }
        }

        if (ServerItemRef.isServerId(itemId)) {
            for (type in candidateTypes) {
                val existed = try {
                    libraryPreferences.containsItem(itemId, type, profileId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    false
                }
                if (existed) {
                    try {
                        libraryRepository.removeServerItemLocally(itemId, type)
                        excludedAny = true
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Throwable) {
                    }
                }
            }
        } else {
            for (type in candidateTypes) {
                val existed = try {
                    libraryPreferences.containsItem(itemId, type, profileId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    false
                }
                if (existed) {
                    try {
                        libraryPreferences.removeItem(itemId, type, profileId)
                        excludedAny = true
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Throwable) {
                    }
                }
            }
        }

        if (excludedAny) {
            try {
                metaRepository.clearCache()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
            }
            try {
                serverMatcher.clear()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
            }
            try {
                serverRepository.notifyIndexUpdated()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
            }
        }
        return excludedAny
    }
}
