package com.nuvio.tv.domain.model

import androidx.compose.runtime.Immutable

@Immutable
data class FavoriteBrowseFolderRef(
    val connectionId: String,
    val libraryId: String,
    val title: String,
    val serverName: String = ""
)
