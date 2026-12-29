package com.nuvio.tv.ui.util

import com.nuvio.tv.core.diagnostics.AppDiagnostics
import com.nuvio.tv.core.memory.AppMemoryPressure
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.data.mediaserver.ServerItemRef
import com.nuvio.tv.domain.repository.MetaRepository
import com.nuvio.tv.domain.repository.WatchProgressRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch

/**
 * Debounced background metadata prefetcher for focused posters.
 *
 * Skips local media-server items (whose details call can trigger SMB index loads, TMDB episode
 * enrichment, and disk writes) and skips background focus prefetching altogether on constrained
 * heaps so scrolling large libraries never accumulates metadata/cache pressure.
 */
internal class FocusMetaPrefetcher(
    private val metaRepository: MetaRepository,
    private val watchProgressRepository: WatchProgressRepository,
    private val diagnosticsTag: String,
    private val maxTrackedIds: Int = DEFAULT_MAX_TRACKED_IDS,
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS
) {
    private val lock = Any()
    private val boundedCapacity = maxTrackedIds.coerceAtLeast(1)
    private val prefetchedIds = object : LinkedHashMap<String, Boolean>(boundedCapacity, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
            size > boundedCapacity
    }
    private var prefetchJob: Job? = null
    private var activePrefetchId: String? = null

    fun prefetchOnFocus(scope: CoroutineScope, id: String, type: String) {
        if (shouldSkip(id)) {
            cancelPending()
            return
        }
        if (isPrefetched(id)) {
            cancelPendingIfDifferent(id)
            return
        }
        val launchedJob = scope.launch(start = CoroutineStart.LAZY) {
            val currentJob = coroutineContext[Job]
            try {
                delay(debounceMs)
                if (shouldSkip(id) || !markPrefetched(id)) {
                    return@launch
                }
                try {
                    metaRepository.getMetaFromAllAddons(type = type, id = id)
                        .firstOrNull { it !is NetworkResult.Loading }
                    watchProgressRepository.getAllEpisodeProgress(id.substringBefore(":")).firstOrNull()
                } catch (cancelled: CancellationException) {
                    unmarkPrefetched(id)
                    throw cancelled
                } catch (_: Exception) {
                    // Best-effort focus prefetch; never crash UI scrolling.
                } catch (oom: OutOfMemoryError) {
                    unmarkPrefetched(id)
                    // Free caches before recording diagnostics so logging has heap headroom.
                    AppMemoryPressure.trimNow(aggressive = true)
                    runCatching {
                        AppDiagnostics.recordError(
                            diagnosticsTag,
                            "Out of memory prefetching metadata on focus for $id",
                            oom
                        )
                    }
                }
            } finally {
                synchronized(lock) {
                    if (prefetchJob === currentJob) {
                        prefetchJob = null
                        activePrefetchId = null
                    }
                }
            }
        }
        val previousJob = synchronized(lock) {
            val previous = prefetchJob
            prefetchJob = launchedJob
            activePrefetchId = id
            previous
        }
        previousJob?.cancel()
        launchedJob.start()
    }

    internal fun trackedCountForTest(): Int = synchronized(lock) { prefetchedIds.size }

    private fun cancelPending() {
        val jobToCancel = synchronized(lock) {
            val current = prefetchJob
            prefetchJob = null
            activePrefetchId = null
            current
        }
        jobToCancel?.cancel()
    }

    private fun cancelPendingIfDifferent(id: String) {
        val jobToCancel = synchronized(lock) {
            if (activePrefetchId == id) return
            val current = prefetchJob
            prefetchJob = null
            activePrefetchId = null
            current
        }
        jobToCancel?.cancel()
    }

    private fun shouldSkip(id: String): Boolean {
        val trimmed = id.trim()
        return trimmed.isEmpty() || ServerItemRef.isServerId(trimmed) || AppMemoryPressure.isConstrainedHeap()
    }

    private fun isPrefetched(id: String): Boolean = synchronized(lock) {
        prefetchedIds[id] != null
    }

    private fun markPrefetched(id: String): Boolean = synchronized(lock) {
        if (prefetchedIds[id] != null) return false
        prefetchedIds[id] = true
        true
    }

    private fun unmarkPrefetched(id: String) = synchronized(lock) {
        prefetchedIds.remove(id)
    }

    companion object {
        internal const val DEFAULT_MAX_TRACKED_IDS = 128
        internal const val DEFAULT_DEBOUNCE_MS = 150L
    }
}
