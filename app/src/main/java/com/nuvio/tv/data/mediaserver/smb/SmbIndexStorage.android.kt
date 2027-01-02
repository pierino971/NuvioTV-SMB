package com.nuvio.tv.data.mediaserver.smb

import android.content.Context
import android.util.Log
import com.nuvio.tv.core.diagnostics.AppDiagnostics
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

internal sealed interface SmbIndexLoadResult {
    data class Loaded(val index: SmbConnectionIndex) : SmbIndexLoadResult
    data object NotFound : SmbIndexLoadResult
    data class Failed(val error: Throwable, val message: String) : SmbIndexLoadResult
}

@OptIn(ExperimentalSerializationApi::class)
internal object SmbIndexStorage {
    private val tag = "SmbIndexStorage"
    private val lock = Any()
    private val SAFE_NAME = Regex("[^A-Za-z0-9._-]")
    private var rootDir: File? = null
    private val memoryFallback = mutableMapOf<String, String>()
    private val summaryMemoryFallback = mutableMapOf<String, SmbIndexSummarySidecar>()
    private val nfoMemoryFallback = mutableMapOf<String, Map<String, Map<String, ParsedNfoMetadata>>>()
    private val exclusionsMemoryFallback = mutableMapOf<String, SmbExclusionList>()
    private val nfoSerializer = MapSerializer(
        String.serializer(),
        MapSerializer(String.serializer(), ParsedNfoMetadata.serializer()),
    )
    private const val STREAM_BUFFER_BYTES = 32 * 1024

    fun initialize(context: Context) {
        synchronized(lock) {
            rootDir = File(context.applicationContext.filesDir, "smb-index")
        }
    }

    internal fun initializeForDirectory(directory: File?) {
        synchronized(lock) {
            rootDir = directory
        }
    }

    fun read(connectionId: String): String? = synchronized(lock) {
        val dir = rootDir ?: return@synchronized memoryFallback[connectionId]
        val file = indexFile(dir, connectionId)
        if (!file.isFile) return@synchronized null
        try {
            file.readText(Charsets.UTF_8)
        } catch (oom: OutOfMemoryError) {
            runCatching { Log.e(tag, "OutOfMemoryError reading raw SMB index for $connectionId; preserving file" , oom) }
            AppDiagnostics.recordError("SmbIndexStorage", "Out of memory reading SMB index for $connectionId", oom)
            null
        } catch (err: IOException) {
            runCatching { Log.w(tag, "I/O error reading raw SMB index for $connectionId; preserving file" , err) }
            AppDiagnostics.recordError("SmbIndexStorage", "I/O error reading SMB index for $connectionId", err)
            null
        } catch (err: Throwable) {
            if (err is Error) {
                AppDiagnostics.recordError("SmbIndexStorage", "Fatal error reading SMB index for $connectionId", err)
                return@synchronized null
            }
            runCatching { Log.w(tag, "Failed to read raw SMB index cache for $connectionId; discarding corrupt file" , err) }
            runCatching { file.delete() }
            null
        }
    }

    fun write(connectionId: String, value: String?) {
        synchronized(lock) {
            val dir = rootDir
            if (dir == null) {
                if (value == null) {
                    memoryFallback.remove(connectionId)
                    summaryMemoryFallback.remove(connectionId)
                    nfoMemoryFallback.remove(connectionId)
                } else {
                    memoryFallback[connectionId] = value
                }
                return
            }
            val file = indexFile(dir, connectionId)
            if (value == null) {
                if (file.exists()) file.delete()
                summaryFile(dir, connectionId).takeIf { it.exists() }?.delete()
                nfoFile(dir, connectionId).takeIf { it.exists() }?.delete()
                return
            }
            val temp = File(dir, "${file.name}.tmp")
            try {
                if (!dir.exists()) dir.mkdirs()
                temp.writeText(value, Charsets.UTF_8)
                replaceAtomically(temp, file)
            } catch (err: Throwable) {
                runCatching { Log.w(tag, "Failed to write raw SMB index cache for $connectionId" , err) }
                AppDiagnostics.recordError("SmbIndexStorage", "Failed to write SMB index for $connectionId", err)
                runCatching { temp.delete() }
            }
        }
    }

    fun readIndex(connectionId: String, json: Json): SmbConnectionIndex? =
        (readIndexResult(connectionId, json) as? SmbIndexLoadResult.Loaded)?.index

    fun readIndexResult(connectionId: String, json: Json): SmbIndexLoadResult = synchronized(lock) {
        val dir = rootDir ?: return@synchronized memoryFallback[connectionId]?.let { raw ->
            try {
                SmbIndexLoadResult.Loaded(json.decodeFromString(SmbConnectionIndex.serializer(), raw))
            } catch (_: SerializationException) {
                memoryFallback.remove(connectionId)
                SmbIndexLoadResult.NotFound
            } catch (_: IllegalArgumentException) {
                memoryFallback.remove(connectionId)
                SmbIndexLoadResult.NotFound
            } catch (err: Throwable) {
                AppDiagnostics.recordError("SmbIndexStorage", "Failed to decode in-memory SMB index for $connectionId", err)
                SmbIndexLoadResult.Failed(err, "Failed to decode in-memory SMB index for $connectionId")
            }
        } ?: SmbIndexLoadResult.NotFound
        val file = indexFile(dir, connectionId)
        if (!file.isFile) return@synchronized SmbIndexLoadResult.NotFound
        try {
            val decoded = BufferedInputStream(FileInputStream(file), STREAM_BUFFER_BYTES).use { stream ->
                json.decodeFromStream(SmbConnectionIndex.serializer(), stream)
            }
            SmbIndexLoadResult.Loaded(decoded)
        } catch (err: SerializationException) {
            runCatching { Log.w(tag, "Discarding corrupt SMB index cache for $connectionId", err) }
            AppDiagnostics.recordError("SmbIndexStorage", "Corrupt SMB index cache for $connectionId; resetting", err)
            runCatching { file.delete() }
            runCatching { summaryFile(dir, connectionId).delete() }
            SmbIndexLoadResult.NotFound
        } catch (err: IllegalArgumentException) {
            runCatching { Log.w(tag, "Discarding malformed SMB index cache for $connectionId", err) }
            AppDiagnostics.recordError("SmbIndexStorage", "Malformed SMB index cache for $connectionId; resetting", err)
            runCatching { file.delete() }
            runCatching { summaryFile(dir, connectionId).delete() }
            SmbIndexLoadResult.NotFound
        } catch (oom: OutOfMemoryError) {
            // Never delete the index file on OOM — deleting causes an infinite re-scan crash loop on relaunch.
            val sizeKb = file.length() / 1024
            runCatching { Log.e(tag, "OutOfMemoryError loading SMB index for $connectionId (${file.length()} bytes); preserving file", oom) }
            AppDiagnostics.recordError(
                "SmbIndexStorage",
                "Out of memory loading SMB index for $connectionId ($sizeKb KB)",
                oom,
            )
            SmbIndexLoadResult.Failed(oom, "Out of memory loading SMB index for $connectionId ($sizeKb KB)")
        } catch (err: IOException) {
            runCatching { Log.w(tag, "I/O error loading SMB index for $connectionId; preserving file", err) }
            AppDiagnostics.recordError("SmbIndexStorage", "I/O error loading SMB index for $connectionId", err)
            SmbIndexLoadResult.Failed(err, "I/O error loading SMB index for $connectionId: ${err.message ?: err.javaClass.simpleName}")
        } catch (err: Throwable) {
            runCatching { Log.w(tag, "Unexpected error loading SMB index for $connectionId; preserving file", err) }
            AppDiagnostics.recordError("SmbIndexStorage", "Failed to load SMB index for $connectionId", err)
            SmbIndexLoadResult.Failed(err, "Failed to load SMB index for $connectionId: ${err.message ?: err.javaClass.simpleName}")
        }
    }

    fun writeIndex(connectionId: String, index: SmbConnectionIndex?, json: Json) {
        synchronized(lock) {
            val dir = rootDir
            if (dir == null) {
                if (index == null) {
                    memoryFallback.remove(connectionId)
                    summaryMemoryFallback.remove(connectionId)
                    nfoMemoryFallback.remove(connectionId)
                } else {
                    try {
                        memoryFallback[connectionId] = json.encodeToString(SmbConnectionIndex.serializer(), index)
                    } catch (err: Throwable) {
                        AppDiagnostics.recordError("SmbIndexStorage", "Failed to serialize SMB index in memory", err)
                    }
                }
                return
            }
            val file = indexFile(dir, connectionId)
            if (index == null) {
                if (file.exists()) file.delete()
                summaryFile(dir, connectionId).takeIf { it.exists() }?.delete()
                nfoFile(dir, connectionId).takeIf { it.exists() }?.delete()
                return
            }
            val temp = File(dir, "${file.name}.tmp")
            try {
                if (!dir.exists()) dir.mkdirs()
                BufferedOutputStream(FileOutputStream(temp), STREAM_BUFFER_BYTES).use { stream ->
                    json.encodeToStream(SmbConnectionIndex.serializer(), index, stream)
                    stream.flush()
                }
                replaceAtomically(temp, file)
            } catch (err: Throwable) {
                runCatching { Log.w(tag, "Failed to stream-persist SMB index for $connectionId" , err) }
                AppDiagnostics.recordError("SmbIndexStorage", "Failed to save SMB index for $connectionId", err)
                runCatching { temp.delete() }
            }
        }
    }

    fun readSummary(connectionId: String, json: Json): SmbIndexSummarySidecar? = synchronized(lock) {
        val dir = rootDir ?: return@synchronized summaryMemoryFallback[connectionId]
        val file = summaryFile(dir, connectionId)
        if (!file.isFile) return@synchronized null
        try {
            BufferedInputStream(FileInputStream(file), 4 * 1024).use { stream ->
                json.decodeFromStream(SmbIndexSummarySidecar.serializer(), stream)
            }
        } catch (err: SerializationException) {
            runCatching { file.delete() }
            null
        } catch (err: IllegalArgumentException) {
            runCatching { file.delete() }
            null
        } catch (_: Throwable) {
            null
        }
    }

    fun writeSummary(connectionId: String, sidecar: SmbIndexSummarySidecar?, json: Json) {
        synchronized(lock) {
            val dir = rootDir
            if (dir == null) {
                if (sidecar == null) summaryMemoryFallback.remove(connectionId)
                else summaryMemoryFallback[connectionId] = sidecar
                return
            }
            val file = summaryFile(dir, connectionId)
            if (sidecar == null) {
                if (file.exists()) file.delete()
                return
            }
            val temp = File(dir, "${file.name}.tmp")
            try {
                if (!dir.exists()) dir.mkdirs()
                BufferedOutputStream(FileOutputStream(temp), 4 * 1024).use { stream ->
                    json.encodeToStream(SmbIndexSummarySidecar.serializer(), sidecar, stream)
                    stream.flush()
                }
                replaceAtomically(temp, file)
            } catch (_: Throwable) {
                runCatching { temp.delete() }
            }
        }
    }

    fun readNfoCache(connectionId: String, json: Json): Map<String, Map<String, ParsedNfoMetadata>> =
        synchronized(lock) {
            val dir = rootDir ?: return@synchronized nfoMemoryFallback[connectionId].orEmpty()
            val file = nfoFile(dir, connectionId)
            if (!file.isFile) return@synchronized emptyMap()
            try {
                BufferedInputStream(FileInputStream(file), STREAM_BUFFER_BYTES).use { stream ->
                    json.decodeFromStream(nfoSerializer, stream)
                }
            } catch (err: SerializationException) {
                runCatching { file.delete() }
                emptyMap()
            } catch (err: IllegalArgumentException) {
                runCatching { file.delete() }
                emptyMap()
            } catch (_: Throwable) {
                emptyMap()
            }
        }

    fun writeNfoCache(
        connectionId: String,
        cache: Map<String, Map<String, ParsedNfoMetadata>>?,
        json: Json,
    ) {
        synchronized(lock) {
            val dir = rootDir
            if (dir == null) {
                if (cache.isNullOrEmpty()) nfoMemoryFallback.remove(connectionId)
                else nfoMemoryFallback[connectionId] = cache
                return
            }
            val file = nfoFile(dir, connectionId)
            if (cache.isNullOrEmpty()) {
                if (file.exists()) file.delete()
                return
            }
            val temp = File(dir, "${file.name}.tmp")
            try {
                if (!dir.exists()) dir.mkdirs()
                BufferedOutputStream(FileOutputStream(temp), STREAM_BUFFER_BYTES).use { stream ->
                    json.encodeToStream(nfoSerializer, cache, stream)
                    stream.flush()
                }
                replaceAtomically(temp, file)
            } catch (_: Throwable) {
                runCatching { temp.delete() }
            }
        }
    }

    fun readExclusions(connectionId: String, json: Json): SmbExclusionList =
        readExclusionsOrNull(connectionId, json) ?: SmbExclusionList()

    /**
     * Returns `null` when an unexpected I/O error prevents reading the sidecar so callers
     * do not cache a transient failure as an empty exclusion list.
     */
    fun readExclusionsOrNull(connectionId: String, json: Json): SmbExclusionList? = synchronized(lock) {
        val dir = rootDir ?: return@synchronized exclusionsMemoryFallback[connectionId] ?: SmbExclusionList()
        val file = exclusionsFile(dir, connectionId)
        if (!file.isFile) return@synchronized SmbExclusionList()
        try {
            BufferedInputStream(FileInputStream(file), 4 * 1024).use { stream ->
                json.decodeFromStream(SmbExclusionList.serializer(), stream)
            }
        } catch (err: SerializationException) {
            runCatching { Log.w(tag, "Corrupt exclusions file for $connectionId; deleting", err) }
            runCatching { file.delete() }
            SmbExclusionList()
        } catch (err: IllegalArgumentException) {
            runCatching { Log.w(tag, "Invalid exclusions file for $connectionId; deleting", err) }
            runCatching { file.delete() }
            SmbExclusionList()
        } catch (err: Throwable) {
            runCatching { Log.w(tag, "Failed to read exclusions file for $connectionId", err) }
            null
        }
    }

    fun writeExclusions(connectionId: String, exclusions: SmbExclusionList?, json: Json): Boolean {
        synchronized(lock) {
            val dir = rootDir
            if (dir == null) {
                if (exclusions == null || exclusions.entries.isEmpty()) {
                    exclusionsMemoryFallback.remove(connectionId)
                } else {
                    exclusionsMemoryFallback[connectionId] = exclusions
                }
                return true
            }
            val file = exclusionsFile(dir, connectionId)
            if (exclusions == null || exclusions.entries.isEmpty()) {
                return if (file.exists()) file.delete() else true
            }
            val temp = File(dir, "${file.name}.tmp")
            return try {
                if (!dir.exists()) dir.mkdirs()
                BufferedOutputStream(FileOutputStream(temp), 4 * 1024).use { stream ->
                    json.encodeToStream(SmbExclusionList.serializer(), exclusions, stream)
                    stream.flush()
                }
                replaceAtomically(temp, file)
                true
            } catch (err: Throwable) {
                runCatching { Log.w(tag, "Failed to write exclusions file for $connectionId", err) }
                runCatching { temp.delete() }
                false
            }
        }
    }

    fun deleteExclusions(connectionId: String) {
        synchronized(lock) {
            val dir = rootDir
            if (dir == null) {
                exclusionsMemoryFallback.remove(connectionId)
                return
            }
            exclusionsFile(dir, connectionId).takeIf { it.exists() }?.delete()
        }
    }

    /**
     * Clears cached index, summary, and NFO sidecars while preserving `*.exclusions.json`.
     */
    fun clearCacheFiles() {
        synchronized(lock) {
            val dir = rootDir
            if (dir == null) {
                memoryFallback.clear()
                summaryMemoryFallback.clear()
                nfoMemoryFallback.clear()
                return
            }
            if (!dir.exists()) return
            dir.listFiles()?.forEach { child ->
                if (child.isFile && !child.name.endsWith(".exclusions.json")) {
                    child.delete()
                }
            }
        }
    }

    fun clearAll() {
        synchronized(lock) {
            val dir = rootDir
            if (dir == null) {
                memoryFallback.clear()
                summaryMemoryFallback.clear()
                nfoMemoryFallback.clear()
                exclusionsMemoryFallback.clear()
                return
            }
            if (!dir.exists()) return
            dir.listFiles()?.forEach { child ->
                if (child.isFile) child.delete()
            }
        }
    }

    private fun replaceAtomically(temp: File, file: File) {
        if (temp.renameTo(file)) return
        if (file.exists()) file.delete()
        if (!temp.renameTo(file)) {
            temp.copyTo(file, overwrite = true)
            temp.delete()
        }
    }

    private fun indexFile(dir: File, connectionId: String): File {
        val safe = connectionId.replace(SAFE_NAME, "_")
        return File(dir, "$safe.json")
    }

    private fun summaryFile(dir: File, connectionId: String): File {
        val safe = connectionId.replace(SAFE_NAME, "_")
        return File(dir, "$safe.summary.json")
    }

    private fun nfoFile(dir: File, connectionId: String): File {
        val safe = connectionId.replace(SAFE_NAME, "_")
        return File(dir, "$safe.nfo.json")
    }

    private fun exclusionsFile(dir: File, connectionId: String): File {
        val safe = connectionId.replace(SAFE_NAME, "_")
        return File(dir, "$safe.exclusions.json")
    }
}
