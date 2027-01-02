package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.google.gson.Gson
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.tracking.TrackingListStatus
import com.nuvio.tv.core.sync.library.LibrarySyncLocalStore
import com.nuvio.tv.data.mediaserver.ServerItemRef
import com.nuvio.tv.data.mediaserver.smb.SmbArtworkLink
import com.nuvio.tv.domain.model.LibraryDeltaApplyResult
import com.nuvio.tv.domain.model.LibraryDeltaEvent
import com.nuvio.tv.domain.model.LibrarySnapshotApplyResult
import com.nuvio.tv.domain.model.LibraryStatusChange
import com.nuvio.tv.domain.model.LibrarySyncKey
import com.nuvio.tv.domain.model.LibrarySyncReducer
import com.nuvio.tv.domain.model.LibrarySyncState
import com.nuvio.tv.domain.model.SavedLibraryItem
import com.nuvio.tv.domain.model.librarySyncIdentity
import com.nuvio.tv.domain.model.toLibrarySyncKey
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import java.lang.ref.SoftReference
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
@OptIn(ExperimentalCoroutinesApi::class)
class LibraryPreferences internal constructor(
    private val factory: ProfileDataStoreFactory,
    private val profileManager: ProfileManager,
    private val gson: Gson,
    private val decodeJson: (String, Class<*>) -> Any? = { raw, type -> gson.fromJson(raw, type) }
) : LibrarySyncLocalStore {
    @Inject
    constructor(
        factory: ProfileDataStoreFactory,
        profileManager: ProfileManager
    ) : this(
        factory = factory,
        profileManager = profileManager,
        gson = Gson()
    )

    private val libraryItemsKey = stringSetPreferencesKey("library_items")
    private val sortOptionKey = stringPreferencesKey("library_sort_option")
    private val lastSelectedListKey = stringPreferencesKey("library_last_selected_list")
    private val lastSelectedTypeKey = stringPreferencesKey("library_last_selected_type")
    private val deltaCursorKey = longPreferencesKey("library_delta_cursor")
    private val deltaInitializedKey = booleanPreferencesKey("library_delta_initialized")
    private val pendingUpsertKeysKey = stringSetPreferencesKey("library_pending_upserts")
    private val pendingDeleteKeysKey = stringSetPreferencesKey("library_pending_deletes")
    private val mutationRevisionKey = longPreferencesKey("library_mutation_revision")
    private val snapshotVersionKey = intPreferencesKey("library_snapshot_version")
    private val serverItemsCompactedKey = booleanPreferencesKey("library_server_items_compacted_v1")
    private val decodedItemsCache = ConcurrentHashMap<Int, DecodedItemsCacheEntry>()
    private val decodeProfileLocks = ConcurrentHashMap<Int, Any>()

    init {
        lastInstanceRef = WeakReference(this)
    }

    private class DecodedItemsCacheEntry(
        val rawItems: Set<String>,
        val rawUpserts: Set<String>,
        val rawDeletes: Set<String>,
        val itemsRef: SoftReference<List<SavedLibraryItem>>,
    ) {
        fun matches(
            rawItems: Set<String>,
            rawUpserts: Set<String>,
            rawDeletes: Set<String>,
        ): Boolean {
            if (this.rawItems !== rawItems && this.rawItems != rawItems) return false
            if (this.rawUpserts !== rawUpserts && this.rawUpserts != rawUpserts) return false
            return this.rawDeletes === rawDeletes || this.rawDeletes == rawDeletes
        }
    }

    fun clearDecodeCache() {
        decodedItemsCache.clear()
    }

    private fun decodeLockFor(profileId: Int): Any {
        decodeProfileLocks[profileId]?.let { return it }
        val candidate = Any()
        return decodeProfileLocks.putIfAbsent(profileId, candidate) ?: candidate
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> decodeJsonOrNull(raw: String, type: Class<T>): T? = try {
        decodeJson(raw, type) as? T
    } catch (_: Exception) {
        // Only skip malformed/corrupt JSON entries; NEVER swallow OutOfMemoryError / Error
        // so OOM can never silently drop saved items and persist a truncated library.
        null
    }

    private fun decodeSanitizedItems(
        profileId: Int,
        rawItems: Set<String>,
        rawUpserts: Set<String>,
        rawDeletes: Set<String>,
    ): List<SavedLibraryItem> {
        decodedItemsCache[profileId]?.let { cached ->
            val cachedItems = cached.itemsRef.get()
            if (cachedItems != null && cached.matches(rawItems, rawUpserts, rawDeletes)) {
                return cachedItems
            }
        }
        return synchronized(decodeLockFor(profileId)) {
            decodedItemsCache[profileId]?.let { cached ->
                val cachedItems = cached.itemsRef.get()
                if (cachedItems != null && cached.matches(rawItems, rawUpserts, rawDeletes)) {
                    return@synchronized cachedItems
                }
            }
            val decoded = LibrarySyncReducer.sanitize(
                LibrarySyncState(
                    items = rawItems.mapNotNull { value ->
                        decodeJsonOrNull(value, SavedLibraryItem::class.java)
                    },
                    pendingUpsertKeys = rawUpserts.mapNotNull { value ->
                        decodeJsonOrNull(value, LibrarySyncKey::class.java)
                    },
                    pendingDeleteKeys = rawDeletes.mapNotNull { value ->
                        decodeJsonOrNull(value, LibrarySyncKey::class.java)
                    }
                )
            ).items
            decodedItemsCache[profileId] = DecodedItemsCacheEntry(
                rawItems = rawItems,
                rawUpserts = rawUpserts,
                rawDeletes = rawDeletes,
                itemsRef = SoftReference(decoded),
            )
            decoded
        }
    }

    private fun store(profileId: Int = profileManager.activeProfileId.value) =
        factory.get(profileId, FEATURE)

    val sortOption: Flow<String?> = profileManager.activeProfileId.flatMapLatest { profileId ->
        factory.get(profileId, FEATURE).data.map { preferences ->
            preferences[sortOptionKey]
        }
    }

    val libraryItems: Flow<List<SavedLibraryItem>> =
        profileManager.activeProfileId.flatMapLatest(::observeItems)

    fun observeItems(profileId: Int): Flow<List<SavedLibraryItem>> =
        factory.get(profileId, FEATURE).data
            .map { preferences ->
                Triple(
                    preferences[libraryItemsKey].orEmpty(),
                    preferences[pendingUpsertKeysKey].orEmpty(),
                    preferences[pendingDeleteKeysKey].orEmpty()
                )
            }
            .distinctUntilChanged()
            .map { (rawItems, rawUpserts, rawDeletes) ->
                decodeSanitizedItems(profileId, rawItems, rawUpserts, rawDeletes)
            }

    suspend fun setSortOption(key: String) {
        store().edit { preferences ->
            preferences[sortOptionKey] = key
        }
    }

    val lastSelectedList: Flow<String?> = profileManager.activeProfileId.flatMapLatest { profileId ->
        factory.get(profileId, FEATURE).data.map { preferences ->
            preferences[lastSelectedListKey]
        }
    }

    suspend fun setLastSelectedList(key: String) {
        store().edit { preferences ->
            preferences[lastSelectedListKey] = key
        }
    }

    val lastSelectedType: Flow<String?> = profileManager.activeProfileId.flatMapLatest { profileId ->
        factory.get(profileId, FEATURE).data.map { preferences ->
            preferences[lastSelectedTypeKey]
        }
    }

    suspend fun setLastSelectedType(key: String) {
        store().edit { preferences ->
            preferences[lastSelectedTypeKey] = key
        }
    }

    fun isInLibrary(itemId: String, itemType: String): Flow<Boolean> {
        return libraryItems.map { items ->
            items.any { item ->
                item.id == itemId && item.type.equals(itemType, ignoreCase = true)
            }
        }
    }

    suspend fun containsItem(
        itemId: String,
        itemType: String,
        profileId: Int = profileManager.activeProfileId.value
    ): Boolean {
        return getSyncState(profileId).items.any { item ->
            item.id == itemId && item.type.equals(itemType, ignoreCase = true)
        }
    }

    suspend fun addItem(
        item: SavedLibraryItem,
        profileId: Int = profileManager.activeProfileId.value
    ) {
        store(profileId).edit { preferences ->
            val updated = LibrarySyncReducer.upsertLocal(
                state = preferences.toLibrarySyncState(),
                item = item,
                nowEpochMs = System.currentTimeMillis()
            )
            preferences.writeLibrarySyncState(updated, profileId)
        }
    }

    suspend fun getExistingItemIdentities(
        profileId: Int = profileManager.activeProfileId.value
    ): Set<String> {
        val preferences = store(profileId).data.first()
        val items = decodeSanitizedItems(
            profileId = profileId,
            rawItems = preferences[libraryItemsKey].orEmpty(),
            rawUpserts = preferences[pendingUpsertKeysKey].orEmpty(),
            rawDeletes = preferences[pendingDeleteKeysKey].orEmpty(),
        )
        if (items.isEmpty()) return emptySet()
        val ids = HashSet<String>(items.size)
        items.forEach { item ->
            if (item.id.isNotBlank() && item.type.isNotBlank()) {
                ids.add(librarySyncIdentity(item.id, item.type))
            }
        }
        return ids
    }

    suspend fun getExistingServerItems(
        profileId: Int = profileManager.activeProfileId.value
    ): Map<String, SavedLibraryItem> {
        val preferences = store(profileId).data.first()
        val items = decodeSanitizedItems(
            profileId = profileId,
            rawItems = preferences[libraryItemsKey].orEmpty(),
            rawUpserts = preferences[pendingUpsertKeysKey].orEmpty(),
            rawDeletes = preferences[pendingDeleteKeysKey].orEmpty(),
        )
        if (items.isEmpty()) return emptyMap()
        val serverItems = HashMap<String, SavedLibraryItem>()
        items.forEach { item ->
            if (item.id.isNotBlank() && item.type.isNotBlank() && ServerItemRef.isServerId(item.id)) {
                serverItems[librarySyncIdentity(item.id, item.type)] = item
            }
        }
        return serverItems
    }

    /**
     * Updates compact display fields on existing media-server (`srv1:`) saved library items after a
     * rescan or metadata/artwork preference change. Strictly strips `background` and `description`
     * to preserve low-RAM TV heap limits, preserves user status/timestamps, never queues remote
     * sync upserts, and performs zero writes when nothing changed.
     */
    suspend fun upsertServerDisplayItems(
        items: List<SavedLibraryItem>,
        profileId: Int = profileManager.activeProfileId.value
    ): Int {
        val incomingByIdentity = HashMap<String, SavedLibraryItem>()
        items.forEach { item ->
            if (item.id.isNotBlank() && item.type.isNotBlank() && ServerItemRef.isServerId(item.id)) {
                incomingByIdentity[librarySyncIdentity(item.id, item.type)] = item
            }
        }
        if (incomingByIdentity.isEmpty()) return 0

        var updated = 0
        store(profileId).edit { preferences ->
            updated = 0
            val rawItems = preferences[libraryItemsKey].orEmpty()
            if (rawItems.isEmpty()) return@edit
            val nextRawItems = HashSet<String>(rawItems.size)
            for (raw in rawItems) {
                val parsed = decodeJsonOrNull(raw, SavedLibraryItem::class.java)
                if (parsed != null && parsed.id.isNotBlank() && parsed.type.isNotBlank() && ServerItemRef.isServerId(parsed.id)) {
                    val incoming = incomingByIdentity[librarySyncIdentity(parsed.id, parsed.type)]
                    if (incoming != null && (!parsed.serverDisplayFieldsEqual(incoming) || parsed.background != null || parsed.description != null)) {
                        val compacted = parsed.copy(
                            name = incoming.name,
                            poster = incoming.poster,
                            posterShape = incoming.posterShape,
                            background = null,
                            description = null,
                            releaseInfo = incoming.releaseInfo,
                            imdbRating = incoming.imdbRating,
                            genres = incoming.genres,
                            addonBaseUrl = incoming.addonBaseUrl,
                            logo = incoming.logo,
                            addedAt = incoming.addedAt.takeIf { it > 0L } ?: parsed.addedAt
                        )
                        nextRawItems.add(gson.toJson(compacted))
                        updated++
                    } else {
                        nextRawItems.add(raw)
                    }
                } else {
                    nextRawItems.add(raw)
                }
            }
            if (updated > 0) {
                preferences[libraryItemsKey] = nextRawItems
                decodedItemsCache.remove(profileId)
            }
        }
        return updated
    }

    /**
     * Removes superseded / orphaned media-server (`srv1:`) saved items belonging exclusively to
     * [connectionId] whose identities are no longer present in [activeIdentities] after a full
     * rescan. Never touches other connections or non-server items, never queues cloud deletes,
     * and performs zero writes when nothing is orphaned.
     */
    suspend fun pruneOrphanedServerItemsForConnection(
        connectionId: String,
        activeIdentities: Set<String>,
        profileId: Int = profileManager.activeProfileId.value
    ): Int {
        if (connectionId.isBlank() || activeIdentities.isEmpty()) return 0
        val preflight = store(profileId).data.first()
        val preflightItems = decodeSanitizedItems(
            profileId = profileId,
            rawItems = preflight[libraryItemsKey].orEmpty(),
            rawUpserts = preflight[pendingUpsertKeysKey].orEmpty(),
            rawDeletes = preflight[pendingDeleteKeysKey].orEmpty(),
        )
        val hasOrphans = preflightItems.any { item ->
            val ref = ServerItemRef.parse(item.id)
            ref != null &&
                ref.connectionId == connectionId &&
                librarySyncIdentity(item.id, item.type) !in activeIdentities
        }
        if (!hasOrphans) return 0

        var removed = 0
        store(profileId).edit { preferences ->
            removed = 0
            val rawItems = preferences[libraryItemsKey].orEmpty()
            if (rawItems.isEmpty()) return@edit
            val nextRawItems = HashSet<String>(rawItems.size)
            for (raw in rawItems) {
                val parsed = decodeJsonOrNull(raw, SavedLibraryItem::class.java)
                val ref = parsed?.let { ServerItemRef.parse(it.id) }
                if (parsed != null &&
                    ref != null &&
                    ref.connectionId == connectionId &&
                    parsed.id.isNotBlank() &&
                    parsed.type.isNotBlank() &&
                    librarySyncIdentity(parsed.id, parsed.type) !in activeIdentities
                ) {
                    removed++
                } else {
                    nextRawItems.add(raw)
                }
            }
            if (removed > 0) {
                preferences[libraryItemsKey] = nextRawItems
                decodedItemsCache.remove(profileId)
            }
        }
        return removed
    }

    suspend fun compactBloatedServerItems(
        profileId: Int = profileManager.activeProfileId.value
    ): Int {
        if (store(profileId).data.first()[serverItemsCompactedKey] == true) {
            return 0
        }
        var compacted = 0
        store(profileId).edit { preferences ->
            if (preferences[serverItemsCompactedKey] == true) {
                compacted = 0
                return@edit
            }
            compacted = 0
            val rawItems = preferences[libraryItemsKey].orEmpty()
            if (rawItems.isEmpty()) {
                preferences[serverItemsCompactedKey] = true
                return@edit
            }
            val nextRawItems = HashSet<String>(rawItems.size)
            for (raw in rawItems) {
                val parsed = decodeJsonOrNull(raw, SavedLibraryItem::class.java)
                if (parsed != null &&
                    ServerItemRef.isServerId(parsed.id) &&
                    (parsed.description != null || parsed.background != null)
                ) {
                    nextRawItems.add(gson.toJson(parsed.copy(description = null, background = null)))
                    compacted++
                } else {
                    nextRawItems.add(raw)
                }
            }
            if (compacted > 0) {
                preferences[libraryItemsKey] = nextRawItems
                decodedItemsCache.remove(profileId)
            }
            preferences[serverItemsCompactedKey] = true
        }
        return compacted
    }

    suspend fun importItems(
        items: List<SavedLibraryItem>,
        replace: Boolean,
        profileId: Int = profileManager.activeProfileId.value
    ): Int {
        if (items.isEmpty() && !replace) return 0
        var added = 0
        val nowEpochMs = System.currentTimeMillis()
        store(profileId).edit { preferences ->
            added = 0
            if (!replace) {
                val rawDeletes = preferences[pendingDeleteKeysKey].orEmpty()
                if (rawDeletes.isEmpty()) {
                    val rawItems = preferences[libraryItemsKey].orEmpty()
                    val rawUpserts = preferences[pendingUpsertKeysKey].orEmpty()
                    val existingIdentities = HashSet<String>(rawItems.size + items.size)
                    var canUseFastPath = true
                    for (raw in rawItems) {
                        val parsed = decodeJsonOrNull(raw, SavedLibraryItem::class.java)
                        if (parsed == null || parsed.id.isBlank() || parsed.type.isBlank()) {
                            canUseFastPath = false
                            break
                        }
                        if (!existingIdentities.add(librarySyncIdentity(parsed.id, parsed.type))) {
                            canUseFastPath = false
                            break
                        }
                    }
                    if (canUseFastPath && rawUpserts.isNotEmpty()) {
                        for (raw in rawUpserts) {
                            val parsedKey = decodeJsonOrNull(raw, LibrarySyncKey::class.java)
                            if (parsedKey == null || parsedKey.contentId.isBlank() || parsedKey.contentType.isBlank()) {
                                canUseFastPath = false
                                break
                            }
                            if (librarySyncIdentity(parsedKey.contentId, parsedKey.contentType) !in existingIdentities) {
                                canUseFastPath = false
                                break
                            }
                        }
                    }
                    if (canUseFastPath) {
                        val itemsToAdd = buildList {
                            items.forEach { item ->
                                if (item.id.isBlank() || item.type.isBlank()) return@forEach
                                val identity = librarySyncIdentity(item.id, item.type)
                                if (existingIdentities.add(identity)) {
                                    add(item)
                                }
                            }
                        }
                        added = itemsToAdd.size
                        if (itemsToAdd.isNotEmpty()) {
                            val nextRawItems = HashSet<String>(rawItems.size + itemsToAdd.size)
                            nextRawItems.addAll(rawItems)
                            var nextRawUpserts: HashSet<String>? = null
                            itemsToAdd.forEach { item ->
                                val datedItem = if (item.addedAt == 0L) item.copy(addedAt = nowEpochMs) else item
                                val storedItem = if (datedItem.status == null || datedItem.statusUpdatedAt == 0L) {
                                    datedItem.copy(status = datedItem.effectiveStatus, statusUpdatedAt = nowEpochMs)
                                } else {
                                    datedItem
                                }
                                nextRawItems.add(gson.toJson(storedItem))
                                if (!ServerItemRef.isServerId(storedItem.id)) {
                                    val upsertSet = nextRawUpserts ?: HashSet<String>(rawUpserts.size + itemsToAdd.size).also {
                                        it.addAll(rawUpserts)
                                        nextRawUpserts = it
                                    }
                                    upsertSet.add(gson.toJson(storedItem.toLibrarySyncKey()))
                                }
                            }
                            preferences[libraryItemsKey] = nextRawItems
                            nextRawUpserts?.let { preferences[pendingUpsertKeysKey] = it }
                            preferences[deltaCursorKey] = (preferences[deltaCursorKey] ?: 0L).coerceAtLeast(0L)
                            preferences[mutationRevisionKey] = (preferences[mutationRevisionKey] ?: 0L).coerceAtLeast(0L) + 1L
                            if (itemsToAdd.any { ServerItemRef.isServerId(it.id) && (it.description != null || it.background != null) }) {
                                preferences.remove(serverItemsCompactedKey)
                            }
                            decodedItemsCache.remove(profileId)
                        }
                        return@edit
                    }
                }
            }
            val initialState = preferences.toLibrarySyncState()
            var state = initialState
            if (replace && state.items.isNotEmpty()) {
                state = LibrarySyncReducer.deleteLocalBatch(
                    state = state,
                    keys = state.items.map { it.toLibrarySyncKey() }
                )
            }
            val seenIdentities = state.items
                .filter { it.id.isNotBlank() && it.type.isNotBlank() }
                .mapTo(mutableSetOf()) { librarySyncIdentity(it.id, it.type) }
            val itemsToAdd = buildList {
                items.forEach { item ->
                    if (item.id.isBlank() || item.type.isBlank()) return@forEach
                    val identity = librarySyncIdentity(item.id, item.type)
                    if (seenIdentities.add(identity)) {
                        add(item)
                    }
                }
            }
            added = itemsToAdd.size
            if (itemsToAdd.isNotEmpty()) {
                state = LibrarySyncReducer.upsertLocalBatch(
                    state = state,
                    itemsToUpsert = itemsToAdd,
                    nowEpochMs = nowEpochMs
                )
            }
            if (state != initialState) {
                preferences.writeLibrarySyncState(state, profileId)
            }
            if (replace || itemsToAdd.any { ServerItemRef.isServerId(it.id) && (it.description != null || it.background != null) }) {
                preferences.remove(serverItemsCompactedKey)
            }
        }
        return added
    }

    suspend fun pruneServerItems(
        predicate: (ServerItemRef) -> Boolean,
        profileId: Int = profileManager.activeProfileId.value
    ): Int {
        var removed = 0
        store(profileId).edit { preferences ->
            val initialState = preferences.toLibrarySyncState()
            val keysToDelete = initialState.items.mapNotNull { item ->
                val ref = ServerItemRef.parse(item.id) ?: return@mapNotNull null
                if (predicate(ref)) item.toLibrarySyncKey() else null
            }
            removed = keysToDelete.size
            if (keysToDelete.isNotEmpty()) {
                val updated = LibrarySyncReducer.deleteLocalBatch(
                    state = initialState,
                    keys = keysToDelete
                )
                if (updated != initialState) {
                    preferences.writeLibrarySyncState(updated, profileId)
                }
            }
        }
        return removed
    }

    suspend fun setItemStatus(
        itemId: String,
        itemType: String,
        status: TrackingListStatus,
        profileId: Int = profileManager.activeProfileId.value
    ): Boolean {
        var changed = false
        store(profileId).edit { preferences ->
            val state = preferences.toLibrarySyncState()
            val existing = state.items.firstOrNull { item ->
                item.id == itemId && item.type.equals(itemType, ignoreCase = true)
            } ?: return@edit
            val updated = LibrarySyncReducer.setStatusLocal(
                state = state,
                contentId = existing.id,
                contentType = existing.type,
                status = status,
                statusUpdatedAt = maxOf(System.currentTimeMillis(), existing.statusUpdatedAt + 1L)
            )
            if (updated != state) {
                preferences.writeLibrarySyncState(updated, profileId)
                changed = true
            }
        }
        return changed
    }

    suspend fun applyStatusChanges(
        changes: List<LibraryStatusChange>,
        profileId: Int
    ): Boolean {
        if (changes.isEmpty()) return false
        var changed = false
        store(profileId).edit { preferences ->
            val state = preferences.toLibrarySyncState()
            val updated = changes.fold(state) { current, change ->
                LibrarySyncReducer.setStatusLocal(
                    state = current,
                    contentId = change.contentId,
                    contentType = change.contentType,
                    status = change.status,
                    statusUpdatedAt = change.statusUpdatedAt
                )
            }
            if (updated != state) {
                preferences.writeLibrarySyncState(updated, profileId)
                changed = true
            }
        }
        return changed
    }

    suspend fun getItem(
        itemId: String,
        itemType: String,
        profileId: Int = profileManager.activeProfileId.value
    ): SavedLibraryItem? {
        return getSyncState(profileId).items.firstOrNull { item ->
            item.id == itemId && item.type.equals(itemType, ignoreCase = true)
        }
    }

    suspend fun removeItem(
        itemId: String,
        itemType: String,
        profileId: Int = profileManager.activeProfileId.value
    ) {
        store(profileId).edit { preferences ->
            val updated = LibrarySyncReducer.deleteLocal(
                state = preferences.toLibrarySyncState(),
                contentId = itemId,
                contentType = itemType
            )
            preferences.writeLibrarySyncState(updated, profileId)
        }
    }

    suspend fun getAllItems(
        profileId: Int = profileManager.activeProfileId.value
    ): List<SavedLibraryItem> {
        return getSyncState(profileId).items
    }

    suspend fun updateLogo(
        id: String,
        type: String,
        logo: String,
        profileId: Int = profileManager.activeProfileId.value
    ) {
        store(profileId).edit { preferences ->
            val state = preferences.toLibrarySyncState()
            val updatedItems = state.items.map { item ->
                if (item.id == id && item.type.equals(type, ignoreCase = true)) {
                    item.copy(logo = logo)
                } else {
                    item
                }
            }
            preferences.writeLibrarySyncState(state.copy(items = updatedItems), profileId)
        }
    }

    override suspend fun getSyncState(profileId: Int): LibrarySyncState {
        return store(profileId).data.first().toLibrarySyncState()
    }

    override suspend fun applyRemoteSnapshot(
        profileId: Int,
        remoteItems: Collection<SavedLibraryItem>,
        cursorEventId: Long
    ): LibrarySnapshotApplyResult {
        lateinit var result: LibrarySnapshotApplyResult
        store(profileId).edit { preferences ->
            result = LibrarySyncReducer.applySnapshot(
                state = preferences.toLibrarySyncState(),
                remoteItems = remoteItems,
                cursorEventId = cursorEventId
            )
            preferences.writeLibrarySyncState(result.state, profileId)
        }
        return result
    }

    override suspend fun applyRemoteDelta(
        profileId: Int,
        events: Collection<LibraryDeltaEvent>
    ): LibraryDeltaApplyResult {
        lateinit var result: LibraryDeltaApplyResult
        store(profileId).edit { preferences ->
            result = LibrarySyncReducer.applyDelta(
                state = preferences.toLibrarySyncState(),
                events = events
            )
            preferences.writeLibrarySyncState(result.state, profileId)
        }
        return result
    }

    override suspend fun queueAllItemsForPush(profileId: Int): LibrarySyncState {
        lateinit var result: LibrarySyncState
        store(profileId).edit { preferences ->
            result = LibrarySyncReducer.queueAllItemsForPush(
                preferences.toLibrarySyncState()
            )
            preferences.writeLibrarySyncState(result, profileId)
        }
        return result
    }

    override suspend fun acknowledgePush(
        profileId: Int,
        expectedMutationRevision: Long
    ): Boolean {
        var acknowledged = false
        store(profileId).edit { preferences ->
            val updated = LibrarySyncReducer.acknowledgePush(
                state = preferences.toLibrarySyncState(),
                expectedMutationRevision = expectedMutationRevision
            )
            if (updated != null) {
                preferences.writeLibrarySyncState(updated, profileId)
                acknowledged = true
            }
        }
        return acknowledged
    }

    private fun Preferences.toLibrarySyncState(): LibrarySyncState {
        return LibrarySyncReducer.sanitize(
            LibrarySyncState(
                items = decodeSet(libraryItemsKey, SavedLibraryItem::class.java),
                deltaCursorEventId = this[deltaCursorKey] ?: 0L,
                deltaInitialized = this[deltaInitializedKey] ?: false,
                pendingUpsertKeys = decodeSet(pendingUpsertKeysKey, LibrarySyncKey::class.java),
                pendingDeleteKeys = decodeSet(pendingDeleteKeysKey, LibrarySyncKey::class.java),
                mutationRevision = this[mutationRevisionKey] ?: 0L,
                snapshotVersion = this[snapshotVersionKey] ?: 0
            )
        )
    }

    private fun MutablePreferences.writeLibrarySyncState(state: LibrarySyncState, profileId: Int? = null) {
        val sanitized = LibrarySyncReducer.sanitize(state)
        this[libraryItemsKey] = sanitized.items.map(gson::toJson).toSet()
        this[deltaCursorKey] = sanitized.deltaCursorEventId
        this[deltaInitializedKey] = sanitized.deltaInitialized
        this[pendingUpsertKeysKey] = sanitized.pendingUpsertKeys.map(gson::toJson).toSet()
        this[pendingDeleteKeysKey] = sanitized.pendingDeleteKeys.map(gson::toJson).toSet()
        this[mutationRevisionKey] = sanitized.mutationRevision
        this[snapshotVersionKey] = sanitized.snapshotVersion
        if (profileId != null) {
            decodedItemsCache.remove(profileId)
        } else {
            decodedItemsCache.clear()
        }
    }

    private fun <T> Preferences.decodeSet(
        key: Preferences.Key<Set<String>>,
        type: Class<T>
    ): List<T> {
        return this[key].orEmpty().mapNotNull { value ->
            decodeJsonOrNull(value, type)
        }
    }

    internal companion object {
        private const val FEATURE = "library_preferences"

        @Volatile
        private var lastInstanceRef: WeakReference<LibraryPreferences>? = null

        internal fun clearDecodeCacheIfInitialized() {
            lastInstanceRef?.get()?.clearDecodeCache()
        }
    }
}

internal fun SavedLibraryItem.serverDisplayFieldsEqual(other: SavedLibraryItem): Boolean =
    name == other.name &&
        SmbArtworkLink.semanticKey(poster) == SmbArtworkLink.semanticKey(other.poster) &&
        posterShape == other.posterShape &&
        SmbArtworkLink.semanticKey(logo) == SmbArtworkLink.semanticKey(other.logo) &&
        releaseInfo == other.releaseInfo &&
        imdbRating == other.imdbRating &&
        genres == other.genres &&
        addonBaseUrl == other.addonBaseUrl &&
        (other.addedAt <= 0L || addedAt == other.addedAt)
