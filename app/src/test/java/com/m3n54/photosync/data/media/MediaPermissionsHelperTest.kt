package com.m3n54.photosync.data.media

import android.Manifest
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class MediaPermissionsHelperTest {

    @Test
    @Config(sdk = [34])
    fun grantsAccessOnAndroid14PartialPhotoSelection() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowApp = Shadows.shadowOf(app)

        assertFalse(MediaPermissionsHelper.hasMediaPermissions(app))
        shadowApp.grantPermissions(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        assertTrue(MediaPermissionsHelper.hasMediaPermissions(app))
        assertTrue(MediaPermissionsHelper.hasPartialMediaPermission(app))
    }

    @Test
    @Config(sdk = [28])
    fun includesWriteExternalStorageOnApi28() {
        val perms = MediaPermissionsHelper.requiredPermissions()
        assertTrue(Manifest.permission.READ_EXTERNAL_STORAGE in perms)
        assertTrue(Manifest.permission.WRITE_EXTERNAL_STORAGE in perms)
    }
}
