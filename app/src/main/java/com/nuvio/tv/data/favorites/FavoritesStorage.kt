package com.nuvio.tv.data.favorites

import android.content.Context
import java.io.File

object FavoritesStorage {
    private val lock = Any()
    private var rootDir: File? = null
    private val memoryFallback = mutableMapOf<Int, StoredFavoritesPayload>()

    fun initialize(context: Context) {
        synchronized(lock) {
            rootDir = File(context.applicationContext.filesDir, "favorites")
        }
    }

    internal fun initializeForDirectory(directory: File?) {
        synchronized(lock) {
            rootDir = directory
        }
    }

    fun loadPayload(profileId: Int): StoredFavoritesPayload = synchronized(lock) {
        val dir = rootDir ?: return@synchronized memoryFallback[profileId] ?: StoredFavoritesPayload()
        val file = profileFile(dir, profileId)
        if (!file.isFile) return@synchronized StoredFavoritesPayload()
        runCatching {
            FavoritesPayloadCodec.decode(file.readText(Charsets.UTF_8))
        }.getOrDefault(StoredFavoritesPayload())
    }

    fun savePayload(profileId: Int, payload: StoredFavoritesPayload) {
        synchronized(lock) {
            val dir = rootDir
            if (dir == null) {
                memoryFallback[profileId] = payload
                return
            }
            if (!dir.exists()) dir.mkdirs()
            val file = profileFile(dir, profileId)
            val temp = File(dir, "${file.name}.tmp")
            runCatching {
                temp.writeText(FavoritesPayloadCodec.encode(payload), Charsets.UTF_8)
                if (!temp.renameTo(file)) {
                    if (file.exists()) file.delete()
                    if (!temp.renameTo(file)) {
                        temp.copyTo(file, overwrite = true)
                        temp.delete()
                    }
                }
            }.onFailure {
                runCatching { temp.delete() }
            }
        }
    }

    fun removeProfile(profileId: Int) {
        synchronized(lock) {
            val dir = rootDir
            if (dir == null) {
                memoryFallback.remove(profileId)
                return
            }
            runCatching { profileFile(dir, profileId).delete() }
        }
    }

    fun clearAll() {
        synchronized(lock) {
            val dir = rootDir
            if (dir == null) {
                memoryFallback.clear()
                return
            }
            if (!dir.exists()) return
            dir.listFiles()?.forEach { child ->
                if (child.isFile) runCatching { child.delete() }
            }
        }
    }

    private fun profileFile(dir: File, profileId: Int): File =
        File(dir, "favorites_p$profileId.json")
}
