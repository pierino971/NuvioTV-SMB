package com.nuvio.tv.core.di

import android.content.Context
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.local.LibraryPreferences
import com.nuvio.tv.data.mediaserver.ServerLibraryExclusionManager
import com.nuvio.tv.data.mediaserver.ServerMatcher
import com.nuvio.tv.data.mediaserver.ServerRepository
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.domain.repository.LibraryRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent

@EntryPoint
@InstallIn(SingletonComponent::class)
interface AppExtrasEntryPoint {
    fun serverRepository(): ServerRepository
    fun serverMatcher(): ServerMatcher
    fun serverLibraryExclusionManager(): ServerLibraryExclusionManager
    fun libraryRepository(): LibraryRepository
    fun libraryPreferences(): LibraryPreferences
    fun layoutPreferenceDataStore(): LayoutPreferenceDataStore
    fun addonRepository(): AddonRepository
    fun profileManager(): ProfileManager

    companion object {
        fun from(context: Context): AppExtrasEntryPoint =
            EntryPointAccessors.fromApplication(context.applicationContext, AppExtrasEntryPoint::class.java)
    }
}
