package com.nuvio.tv.domain.model

import androidx.compose.runtime.Immutable

@Immutable
data class FavoriteBrowseFolderRef(
    val connectionId: String,
    val libraryId: String,
    val title: String,
    val serverName: String = "",
    val relativePath: String? = null,
    val openAsCatalog: Boolean = false,
    val catalogApiType: String? = null
) {
    @Suppress("USELESS_CAST")
    val effectivePath: String
        get() = (relativePath as String?)?.takeIf { it.isNotBlank() } ?: (libraryId as String?).orEmpty()
}
