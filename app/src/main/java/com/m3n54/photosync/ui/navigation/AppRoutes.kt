package com.m3n54.photosync.ui.navigation

import kotlinx.serialization.Serializable

@Serializable
data object GalleryRoute

@Serializable
data class ViewerRoute(val mediaId: Long)

@Serializable
data object SettingsRoute

@Serializable
data object StorageRoute
