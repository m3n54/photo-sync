package com.m3n54.photosync.ui.navigation

import kotlinx.serialization.Serializable

@Serializable
object GalleryRoute

@Serializable
data class ViewerRoute(val mediaId: Long)

@Serializable
object SettingsRoute
