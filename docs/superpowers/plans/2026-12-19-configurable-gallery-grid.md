# Configurable Gallery Grid Size Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add a persistent, configurable gallery grid column count (`2..5`, default `3`) controlled from a `TopAppBar` dropdown menu and 2-finger pinch-to-zoom gestures with smooth column transitions and a light scale preview.

**Architecture:** Store `galleryGridColumns` inside the existing reactive `SyncSettings` / `SyncPreferencesStore` (`StateFlow`) and propagate it through `GalleryUiState` (`GalleryViewModel`). Extract pinch-to-zoom math and column-dependent tile metrics into pure, unit-tested helpers in `ui/gallery/GridZoomGesture.kt`. Wire the `TopAppBar` dropdown, `LazyGridState` anchor preservation, `GridCells.Fixed`, light `graphicsLayer` scale preview, and `animateItem()` transitions inside `GalleryScreen.kt`, connected to `galleryVm::setGalleryGridColumns` in `MainActivity.kt`.

**Tech Stack:** Kotlin 2.0.21, Jetpack Compose (BOM 2024.10.01, Foundation 1.7, Material 3), Android SharedPreferences, JUnit4, Robolectric 4.14, Kotlinx Coroutines Test 1.9.0.

**Spec:** User-confirmed design in conversation (no separate spec document):
- Column range: `2..5`, default `3` (`GridCells.Fixed(columns)`).
- Persistence: reuse `SyncPreferencesStore` (`SyncSettings`).
- `TopAppBar` control: `DropdownMenu` listing 2, 3, 4, and 5 columns with active indicator; hidden when multi-select mode (`selectedIds.isNotEmpty()`) is active.
- Pinch-to-zoom: 2-finger gesture only (does not conflict with 1-finger scroll/tap/long-press), smooth column switch transition (`animateItem()` + anchor scroll preservation) with a light scale preview during pinch.

## Global Constraints

- Target directory: `C:\Menza\photo-sync`, package ID: `com.m3n54.photosync`, `minSdk = 26`, `targetSdk = 35`, `compileSdk = 35`, JVM target `17`.
- Add zero new Gradle dependencies (do NOT add `material-icons-extended`; use a vector drawable in `res/drawable/` for the grid icon and core `Icons.Default.Check` for the active menu item).
- All user-visible UI strings must live in `app/src/main/res/values/strings.xml` in Indonesian.
- Valid column count range is strictly `2..5` (`MIN_GRID_COLUMNS = 2`, `MAX_GRID_COLUMNS = 5`, `DEFAULT_GRID_COLUMNS = 3`); clamp any persisted or passed value into `2..5`.
- Preserve all existing gallery behaviors: 1-finger vertical scroll, tap to open viewer (or toggle selection when selecting), long-press to select, bucket filtering, backup progress/summary banners, and `Free up space`.
- Use Windows PowerShell wrapper `.\gradlew.bat` for all Gradle commands.

---

## File Structure Map

### Files to Create
- `app/src/main/java/com/m3n54/photosync/ui/gallery/GridZoomGesture.kt` — Pure pinch math (`GridPinchState`, `GridPinchResult`, `GridPinchMath`), density metrics (`GridTileMetrics`), and `Modifier.galleryPinchToResizeGrid(...)`.
- `app/src/test/java/com/m3n54/photosync/ui/gallery/GridZoomGestureTest.kt` — Unit tests for `GridPinchMath` and `GridTileMetrics`.
- `app/src/main/res/drawable/ic_grid_view.xml` — 24dp vector icon for the `TopAppBar` grid size button.

### Files to Modify
- `app/src/main/java/com/m3n54/photosync/data/local/SyncPreferencesStore.kt` — Add `galleryGridColumns` to `SyncSettings`, constants, setter with clamping, and SharedPreferences read/write.
- `app/src/test/java/com/m3n54/photosync/data/local/SyncPreferencesStoreTest.kt` — Add assertions for default, persistence across reload, clamping, and updates of `galleryGridColumns`.
- `app/src/main/java/com/m3n54/photosync/ui/gallery/GalleryViewModel.kt` — Add `gridColumns` to `GalleryUiState`, propagate in `GalleryStateMapper.merge`, and add `setGalleryGridColumns(columns: Int)`.
- `app/src/test/java/com/m3n54/photosync/ui/gallery/GalleryViewModelTest.kt` — Verify `gridColumns` mapping and `setGalleryGridColumns` persistence/clamping.
- `app/src/main/res/values/strings.xml` — Add Indonesian strings for grid button content description and dropdown menu options.
- `app/src/main/java/com/m3n54/photosync/ui/gallery/GalleryScreen.kt` — Add `onSetGridColumns`, `TopAppBar` dropdown menu, `rememberLazyGridState` anchor tracking, `GridCells.Fixed(uiState.gridColumns)`, pinch-to-zoom modifier + `graphicsLayer` scale preview, `animateItem()`, and `GridTileMetrics` applied to grid spacing & `MediaGridTile`.
- `app/src/main/java/com/m3n54/photosync/MainActivity.kt` — Wire `onSetGridColumns = galleryVm::setGalleryGridColumns` into `GalleryScreen`.

---

### Task 1: Persist `galleryGridColumns` in `SyncPreferencesStore`

**Files:**
- Modify: `app/src/main/java/com/m3n54/photosync/data/local/SyncPreferencesStore.kt`
- Test: `app/src/test/java/com/m3n54/photosync/data/local/SyncPreferencesStoreTest.kt`

**Interfaces:**
- Produces:
  - `SyncSettings.galleryGridColumns: Int = DEFAULT_GRID_COLUMNS`
  - `SyncSettings.MIN_GRID_COLUMNS = 2`
  - `SyncSettings.MAX_GRID_COLUMNS = 5`
  - `SyncSettings.DEFAULT_GRID_COLUMNS = 3`
  - `SyncPreferencesStore.setGalleryGridColumns(columns: Int)`

- [ ] **Step 1: Write the failing tests in `SyncPreferencesStoreTest.kt`**

Add a new test method inside `SyncPreferencesStoreTest` and verify the default value in `persistsAndUpdatesSyncSettings`:

```kotlin
    @Test
    fun persistsAndClampsGalleryGridColumns() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals(SyncSettings.DEFAULT_GRID_COLUMNS, store.currentSettings().galleryGridColumns)
        assertEquals(3, store.currentSettings().galleryGridColumns)

        store.setGalleryGridColumns(5)
        assertEquals(5, store.currentSettings().galleryGridColumns)
        assertEquals(5, store.settings.value.galleryGridColumns)

        // New store instance reads persisted value
        val reloaded = SyncPreferencesStore(context)
        assertEquals(5, reloaded.currentSettings().galleryGridColumns)

        // Clamping lower and upper bounds
        store.setGalleryGridColumns(1)
        assertEquals(SyncSettings.MIN_GRID_COLUMNS, store.currentSettings().galleryGridColumns)

        store.setGalleryGridColumns(9)
        assertEquals(SyncSettings.MAX_GRID_COLUMNS, store.currentSettings().galleryGridColumns)

        // Out-of-range value written directly to SharedPreferences is clamped on read
        context.getSharedPreferences("photo_sync_prefs", Context.MODE_PRIVATE)
            .edit()
            .putInt("gallery_grid_columns", 99)
            .commit()
        assertEquals(
            SyncSettings.MAX_GRID_COLUMNS,
            SyncPreferencesStore(context).currentSettings().galleryGridColumns
        )
    }
```

- [ ] **Step 2: Run test to verify it fails**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.data.local.SyncPreferencesStoreTest"`
Expected: FAIL with unresolved references (`galleryGridColumns`, `setGalleryGridColumns`, `DEFAULT_GRID_COLUMNS`, `MIN_GRID_COLUMNS`, `MAX_GRID_COLUMNS`).

- [ ] **Step 3: Implement `galleryGridColumns` in `SyncPreferencesStore.kt`**

Update `SyncSettings`, `setGalleryGridColumns`, `update`, `readFromPrefs`, and `companion object`:

```kotlin
data class SyncSettings(
    val autoBackupEnabled: Boolean = false,
    val wifiOnly: Boolean = true,
    val requireCharging: Boolean = false,
    val monitorAllFolders: Boolean = true,
    val monitoredFolders: Set<String> = emptySet(),
    val intervalHours: Long = DEFAULT_INTERVAL_HOURS,
    val galleryGridColumns: Int = DEFAULT_GRID_COLUMNS
) {
    companion object {
        const val DEFAULT_INTERVAL_HOURS = 6L
        const val MIN_GRID_COLUMNS = 2
        const val MAX_GRID_COLUMNS = 5
        const val DEFAULT_GRID_COLUMNS = 3
    }
}
```

Add the setter right after `setIntervalHours`:

```kotlin
    fun setGalleryGridColumns(columns: Int) {
        val validColumns = columns.coerceIn(
            SyncSettings.MIN_GRID_COLUMNS,
            SyncSettings.MAX_GRID_COLUMNS
        )
        update { copy(galleryGridColumns = validColumns) }
    }
```

Inside `update { ... }`, persist the key in the `prefs.edit()` chain:

```kotlin
                .putLong(KEY_INTERVAL_HOURS, next.intervalHours)
                .putInt(KEY_GALLERY_GRID_COLUMNS, next.galleryGridColumns)
                .apply()
```

Inside `readFromPrefs()`, read and clamp the key:

```kotlin
            intervalHours = prefs.getLong(KEY_INTERVAL_HOURS, SyncSettings.DEFAULT_INTERVAL_HOURS)
                .coerceIn(1L, 24L),
            galleryGridColumns = prefs.getInt(
                KEY_GALLERY_GRID_COLUMNS,
                SyncSettings.DEFAULT_GRID_COLUMNS
            ).coerceIn(SyncSettings.MIN_GRID_COLUMNS, SyncSettings.MAX_GRID_COLUMNS)
```

In `SyncPreferencesStore.companion object`, add:

```kotlin
        private const val KEY_GALLERY_GRID_COLUMNS = "gallery_grid_columns"
```

- [ ] **Step 4: Run test to verify it passes**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.data.local.SyncPreferencesStoreTest"`
Expected: PASS (all tests in `SyncPreferencesStoreTest` green).

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/m3n54/photosync/data/local/SyncPreferencesStore.kt app/src/test/java/com/m3n54/photosync/data/local/SyncPreferencesStoreTest.kt
git commit -m "feat: persist gallery grid columns preference"
```

---

### Task 2: Expose `gridColumns` and `setGalleryGridColumns` in `GalleryViewModel`

**Files:**
- Modify: `app/src/main/java/com/m3n54/photosync/ui/gallery/GalleryViewModel.kt`
- Test: `app/src/test/java/com/m3n54/photosync/ui/gallery/GalleryViewModelTest.kt`

**Interfaces:**
- Consumes: `SyncSettings.galleryGridColumns`, `SyncSettings.DEFAULT_GRID_COLUMNS`, `SyncPreferencesStore.setGalleryGridColumns(columns: Int)`
- Produces:
  - `GalleryUiState.gridColumns: Int = SyncSettings.DEFAULT_GRID_COLUMNS`
  - `GalleryViewModel.setGalleryGridColumns(columns: Int)`

- [ ] **Step 1: Write the failing tests in `GalleryViewModelTest.kt`**

Add `SyncSettings` import (`import com.m3n54.photosync.data.local.SyncSettings`) and add two tests inside `GalleryViewModelTest`:

```kotlin
    @Test
    fun mergePropagatesAndClampsGridColumnsFromSettings() {
        val item1 = sampleItem(1L, "Camera", 1024L)

        val defaultState = GalleryStateMapper.merge(listOf(item1), emptyList(), selectedBucket = null)
        assertEquals(SyncSettings.DEFAULT_GRID_COLUMNS, defaultState.gridColumns)

        val fiveColState = GalleryStateMapper.merge(
            listOf(item1),
            emptyList(),
            selectedBucket = null,
            settings = SyncSettings(galleryGridColumns = 5)
        )
        assertEquals(5, fiveColState.gridColumns)

        val clampedState = GalleryStateMapper.merge(
            listOf(item1),
            emptyList(),
            selectedBucket = null,
            settings = SyncSettings(galleryGridColumns = 10)
        )
        assertEquals(SyncSettings.MAX_GRID_COLUMNS, clampedState.gridColumns)
    }

    @Test
    fun setGalleryGridColumnsUpdatesUiStateAndPersistsPreference() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.getSharedPreferences("photo_sync_prefs", android.content.Context.MODE_PRIVATE)
            .edit().clear().commit()
        registerFakeMediaProvider(listOf(sampleItem(10L, "Camera")))
        val db = Room.inMemoryDatabaseBuilder(app, SyncDatabase::class.java).allowMainThreadQueries().build()
        try {
            val mediaRepo = MediaStoreRepository(app.contentResolver)
            val cacheRepo = MediaCacheRepository(mediaRepo)
            val prefsStore = SyncPreferencesStore(app)
            val vm = GalleryViewModel(
                savedStateHandle = SavedStateHandle(),
                syncItemDao = db.syncItemDao(),
                mediaCacheRepo = cacheRepo,
                mediaRepo = mediaRepo,
                prefsStore = prefsStore,
                contentResolver = app.contentResolver
            )
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                vm.uiState.collect {}
            }

            assertEquals(3, vm.uiState.first { it.gridColumns == 3 }.gridColumns)

            vm.setGalleryGridColumns(4)
            assertEquals(4, vm.uiState.first { it.gridColumns == 4 }.gridColumns)
            assertEquals(4, prefsStore.currentSettings().galleryGridColumns)

            vm.setGalleryGridColumns(1)
            assertEquals(2, vm.uiState.first { it.gridColumns == 2 }.gridColumns)
            assertEquals(2, prefsStore.currentSettings().galleryGridColumns)
        } finally {
            db.close()
        }
    }
```

- [ ] **Step 2: Run test to verify it fails**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.ui.gallery.GalleryViewModelTest"`
Expected: FAIL with unresolved references (`gridColumns`, `setGalleryGridColumns`).

- [ ] **Step 3: Implement `gridColumns` and `setGalleryGridColumns` in `GalleryViewModel.kt`**

Add `gridColumns` to `GalleryUiState`:

```kotlin
data class GalleryUiState(
    val items: List<MediaItemWithStatus> = emptyList(),
    val groupedSections: List<GalleryDateSection> = emptyList(),
    val buckets: List<String> = emptyList(),
    val selectedBucket: String? = null,
    val selectedIds: Set<Long> = emptySet(),
    val pendingBackupIds: List<Long> = emptyList(),
    val freeUpEligibleItems: List<LocalMediaItem> = emptyList(),
    val freeUpBytes: Long = 0L,
    val syncProgress: SyncProgress = SyncProgress(),
    val hasPartialMediaAccess: Boolean = false,
    val gridColumns: Int = SyncSettings.DEFAULT_GRID_COLUMNS
)
```

In `GalleryStateMapper.merge(...)`, return the clamped `gridColumns`:

```kotlin
        return GalleryUiState(
            items = filtered,
            groupedSections = groupedSections,
            buckets = buckets,
            selectedBucket = effectiveBucket,
            pendingBackupIds = pendingTargets,
            freeUpEligibleItems = freeUpTargets,
            freeUpBytes = freeUpTargets.sumOf { it.sizeBytes },
            gridColumns = settings.galleryGridColumns.coerceIn(
                SyncSettings.MIN_GRID_COLUMNS,
                SyncSettings.MAX_GRID_COLUMNS
            )
        )
```

In `GalleryViewModel`, add the public action right after `selectBucket`:

```kotlin
    fun setGalleryGridColumns(columns: Int) {
        prefsStore.setGalleryGridColumns(columns)
    }
```

- [ ] **Step 4: Run test to verify it passes**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.ui.gallery.GalleryViewModelTest"`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/m3n54/photosync/ui/gallery/GalleryViewModel.kt app/src/test/java/com/m3n54/photosync/ui/gallery/GalleryViewModelTest.kt
git commit -m "feat: expose gallery grid columns in GalleryViewModel"
```

---

### Task 3: Add Pure Pinch-to-Resize Math, Tile Density Metrics, and Gesture Modifier

**Files:**
- Create: `app/src/main/java/com/m3n54/photosync/ui/gallery/GridZoomGesture.kt`
- Test: `app/src/test/java/com/m3n54/photosync/ui/gallery/GridZoomGestureTest.kt`

**Interfaces:**
- Consumes: `SyncSettings.MIN_GRID_COLUMNS`, `SyncSettings.MAX_GRID_COLUMNS`
- Produces:
  - `data class GridPinchState(val accumulatedZoom: Float = 1f)`
  - `data class GridPinchResult(val nextState: GridPinchState, val newColumns: Int?, val previewScale: Float)`
  - `object GridPinchMath`:
    - `fun onZoomDelta(state: GridPinchState, currentColumns: Int, zoomChange: Float, minColumns: Int = SyncSettings.MIN_GRID_COLUMNS, maxColumns: Int = SyncSettings.MAX_GRID_COLUMNS): GridPinchResult`
  - `data class GridTileMetrics(val spacing: Dp, val cornerRadius: Dp, val selectionBorder: Dp, val playIconSize: Dp, val statusBadgeSize: Dp, val statusBadgePadding: Dp, val spinnerSize: Dp)`
    - `fun forColumns(columns: Int): GridTileMetrics`
  - `fun Modifier.galleryPinchToResizeGrid(currentColumns: Int, onColumnsChanged: (Int) -> Unit, onPreviewScaleChanged: (Float) -> Unit, minColumns: Int = SyncSettings.MIN_GRID_COLUMNS, maxColumns: Int = SyncSettings.MAX_GRID_COLUMNS): Modifier`

- [ ] **Step 1: Write the failing unit tests in `GridZoomGestureTest.kt`**

```kotlin
package com.m3n54.photosync.ui.gallery

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GridZoomGestureTest {

    @Test
    fun zoomInBeyondThresholdReducesColumnsByOneAndResetsAccumulation() {
        val step1 = GridPinchMath.onZoomDelta(
            state = GridPinchState(),
            currentColumns = 4,
            zoomChange = 1.15f
        )
        assertNull(step1.newColumns)
        assertEquals(1.15f, step1.nextState.accumulatedZoom, 0.001f)
        assertTrue(step1.previewScale > 1f && step1.previewScale <= 1.12f)

        val step2 = GridPinchMath.onZoomDelta(
            state = step1.nextState,
            currentColumns = 4,
            zoomChange = 1.12f // 1.15 * 1.12 = 1.288 > 1.25
        )
        assertEquals(3, step2.newColumns)
        assertEquals(1f, step2.nextState.accumulatedZoom, 0.001f)
        assertEquals(1f, step2.previewScale, 0.001f)
    }

    @Test
    fun zoomOutBeyondThresholdIncreasesColumnsByOneAndResetsAccumulation() {
        val result = GridPinchMath.onZoomDelta(
            state = GridPinchState(),
            currentColumns = 3,
            zoomChange = 0.78f // < 0.80
        )
        assertEquals(4, result.newColumns)
        assertEquals(1f, result.nextState.accumulatedZoom, 0.001f)
        assertEquals(1f, result.previewScale, 0.001f)
    }

    @Test
    fun clampsAtMinAndMaxBoundsWithSubtleEdgeResistance() {
        val atMin = GridPinchMath.onZoomDelta(
            state = GridPinchState(),
            currentColumns = 2,
            zoomChange = 1.50f
        )
        assertNull(atMin.newColumns)
        assertTrue(atMin.previewScale in 1.0f..1.03f)

        val atMax = GridPinchMath.onZoomDelta(
            state = GridPinchState(),
            currentColumns = 5,
            zoomChange = 0.50f
        )
        assertNull(atMax.newColumns)
        assertTrue(atMax.previewScale in 0.97f..1.0f)
    }

    @Test
    fun ignoresInvalidZoomChangeValues() {
        val zero = GridPinchMath.onZoomDelta(GridPinchState(1.1f), 3, 0f)
        assertNull(zero.newColumns)
        assertEquals(1.1f, zero.nextState.accumulatedZoom, 0.001f)

        val nan = GridPinchMath.onZoomDelta(GridPinchState(1.1f), 3, Float.NaN)
        assertNull(nan.newColumns)
        assertEquals(1.1f, nan.nextState.accumulatedZoom, 0.001f)
    }

    @Test
    fun tileMetricsScaleDownForDenserGrids() {
        val two = GridTileMetrics.forColumns(2)
        val three = GridTileMetrics.forColumns(3)
        val five = GridTileMetrics.forColumns(5)

        assertTrue(two.playIconSize > three.playIconSize)
        assertTrue(three.playIconSize > five.playIconSize)
        assertTrue(two.statusBadgeSize >= three.statusBadgeSize)
        assertTrue(three.statusBadgeSize > five.statusBadgeSize)
        assertTrue(three.spacing >= five.spacing)
        assertEquals(4.dp, three.spacing)
        assertEquals(2.dp, five.spacing)
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.ui.gallery.GridZoomGestureTest"`
Expected: FAIL with unresolved references (`GridPinchMath`, `GridPinchState`, `GridTileMetrics`).

- [ ] **Step 3: Implement `GridZoomGesture.kt`**

```kotlin
package com.m3n54.photosync.ui.gallery

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.m3n54.photosync.data.local.SyncSettings

data class GridPinchState(
    val accumulatedZoom: Float = 1f
)

data class GridPinchResult(
    val nextState: GridPinchState,
    val newColumns: Int?,
    val previewScale: Float
)

object GridPinchMath {
    const val ZOOM_IN_THRESHOLD = 1.25f
    const val ZOOM_OUT_THRESHOLD = 0.80f
    private const val PREVIEW_MIN_SCALE = 0.90f
    private const val PREVIEW_MAX_SCALE = 1.12f
    private const val EDGE_MIN_SCALE = 0.97f
    private const val EDGE_MAX_SCALE = 1.03f

    fun onZoomDelta(
        state: GridPinchState,
        currentColumns: Int,
        zoomChange: Float,
        minColumns: Int = SyncSettings.MIN_GRID_COLUMNS,
        maxColumns: Int = SyncSettings.MAX_GRID_COLUMNS
    ): GridPinchResult {
        if (!zoomChange.isFinite() || zoomChange <= 0f) {
            return GridPinchResult(
                nextState = state,
                newColumns = null,
                previewScale = previewScaleFor(state.accumulatedZoom, currentColumns, minColumns, maxColumns)
            )
        }

        val clampedColumns = currentColumns.coerceIn(minColumns, maxColumns)
        val nextZoom = (state.accumulatedZoom * zoomChange).coerceIn(0.5f, 2.0f)

        return when {
            nextZoom >= ZOOM_IN_THRESHOLD && clampedColumns > minColumns -> {
                GridPinchResult(
                    nextState = GridPinchState(accumulatedZoom = 1f),
                    newColumns = clampedColumns - 1,
                    previewScale = 1f
                )
            }
            nextZoom <= ZOOM_OUT_THRESHOLD && clampedColumns < maxColumns -> {
                GridPinchResult(
                    nextState = GridPinchState(accumulatedZoom = 1f),
                    newColumns = clampedColumns + 1,
                    previewScale = 1f
                )
            }
            else -> {
                GridPinchResult(
                    nextState = GridPinchState(accumulatedZoom = nextZoom),
                    newColumns = null,
                    previewScale = previewScaleFor(nextZoom, clampedColumns, minColumns, maxColumns)
                )
            }
        }
    }

    private fun previewScaleFor(
        accumulatedZoom: Float,
        currentColumns: Int,
        minColumns: Int,
        maxColumns: Int
    ): Float {
        return when {
            accumulatedZoom > 1f && currentColumns <= minColumns -> {
                val damped = 1f + (accumulatedZoom - 1f) * 0.1f
                damped.coerceIn(1f, EDGE_MAX_SCALE)
            }
            accumulatedZoom < 1f && currentColumns >= maxColumns -> {
                val damped = 1f - (1f - accumulatedZoom) * 0.1f
                damped.coerceIn(EDGE_MIN_SCALE, 1f)
            }
            else -> {
                val damped = 1f + (accumulatedZoom - 1f) * 0.45f
                damped.coerceIn(PREVIEW_MIN_SCALE, PREVIEW_MAX_SCALE)
            }
        }
    }
}

data class GridTileMetrics(
    val spacing: Dp,
    val cornerRadius: Dp,
    val selectionBorder: Dp,
    val playIconSize: Dp,
    val statusBadgeSize: Dp,
    val statusBadgePadding: Dp,
    val spinnerSize: Dp
) {
    companion object {
        fun forColumns(columns: Int): GridTileMetrics = when (columns.coerceIn(2, 5)) {
            2 -> GridTileMetrics(
                spacing = 6.dp,
                cornerRadius = 8.dp,
                selectionBorder = 3.dp,
                playIconSize = 40.dp,
                statusBadgeSize = 22.dp,
                statusBadgePadding = 6.dp,
                spinnerSize = 18.dp
            )
            3 -> GridTileMetrics(
                spacing = 4.dp,
                cornerRadius = 6.dp,
                selectionBorder = 3.dp,
                playIconSize = 32.dp,
                statusBadgeSize = 18.dp,
                statusBadgePadding = 4.dp,
                spinnerSize = 14.dp
            )
            4 -> GridTileMetrics(
                spacing = 3.dp,
                cornerRadius = 4.dp,
                selectionBorder = 2.dp,
                playIconSize = 24.dp,
                statusBadgeSize = 15.dp,
                statusBadgePadding = 3.dp,
                spinnerSize = 12.dp
            )
            else -> GridTileMetrics(
                spacing = 2.dp,
                cornerRadius = 2.dp,
                selectionBorder = 2.dp,
                playIconSize = 20.dp,
                statusBadgeSize = 13.dp,
                statusBadgePadding = 2.dp,
                spinnerSize = 10.dp
            )
        }
    }
}

/**
 * Detects 2-finger pinch gestures to step the gallery column count while letting
 * 1-finger scroll, tap, and long-press pass through untouched to LazyVerticalGrid.
 */
fun Modifier.galleryPinchToResizeGrid(
    currentColumns: Int,
    onColumnsChanged: (Int) -> Unit,
    onPreviewScaleChanged: (Float) -> Unit,
    minColumns: Int = SyncSettings.MIN_GRID_COLUMNS,
    maxColumns: Int = SyncSettings.MAX_GRID_COLUMNS
): Modifier = composed {
    val latestColumns by rememberUpdatedState(currentColumns)
    val latestOnColumnsChanged by rememberUpdatedState(onColumnsChanged)
    val latestOnPreviewScaleChanged by rememberUpdatedState(onPreviewScaleChanged)

    pointerInput(minColumns, maxColumns) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false)
            var pinchState = GridPinchState()
            var isPinching = false

            do {
                val event = awaitPointerEvent()
                val pressedCount = event.changes.count { it.pressed }
                if (pressedCount >= 2) {
                    isPinching = true
                    val zoomChange = event.calculateZoom()
                    if (zoomChange != 1f) {
                        val result = GridPinchMath.onZoomDelta(
                            state = pinchState,
                            currentColumns = latestColumns,
                            zoomChange = zoomChange,
                            minColumns = minColumns,
                            maxColumns = maxColumns
                        )
                        pinchState = result.nextState
                        latestOnPreviewScaleChanged(result.previewScale)
                        val updated = result.newColumns
                        if (updated != null && updated != latestColumns) {
                            latestOnColumnsChanged(updated)
                        }
                        event.changes.forEach { change ->
                            if (change.positionChanged()) {
                                change.consume()
                            }
                        }
                    }
                }
            } while (event.changes.any { it.pressed })

            if (isPinching) {
                latestOnPreviewScaleChanged(1f)
            }
        }
    }
}
```

- [ ] **Step 4: Run test to verify it passes**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "com.m3n54.photosync.ui.gallery.GridZoomGestureTest"`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/m3n54/photosync/ui/gallery/GridZoomGesture.kt app/src/test/java/com/m3n54/photosync/ui/gallery/GridZoomGestureTest.kt
git commit -m "feat: add pinch-to-resize math and density metrics for gallery grid"
```

---

### Task 4: Add Grid Icon Drawable and Indonesian String Resources

**Files:**
- Create: `app/src/main/res/drawable/ic_grid_view.xml`
- Modify: `app/src/main/res/values/strings.xml`

**Interfaces:**
- Produces:
  - `R.drawable.ic_grid_view`
  - `R.string.action_grid_size`
  - `R.string.grid_columns_option`

- [ ] **Step 1: Create `app/src/main/res/drawable/ic_grid_view.xml`**

Matches existing repo drawable style (24dp viewport, white fill, tinted by Material `Icon`):

```xml
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="24dp"
    android:height="24dp"
    android:viewportWidth="24"
    android:viewportHeight="24"
    android:tint="#FFFFFF">
    <path
        android:fillColor="@android:color/white"
        android:pathData="M3,3v8h8L11,3L3,3zM9,9L5,9L5,5h4v4zM3,13v8h8v-8L3,13zM9,19L5,19v-4h4v4zM13,3v8h8L21,3h-8zM19,9h-4L15,5h4v4zM13,13v8h8v-8h-8zM19,19h-4v-4h4v4z" />
</vector>
```

- [ ] **Step 2: Add grid strings in `app/src/main/res/values/strings.xml`**

Add right after `action_settings`:

```xml
    <string name="action_grid_size">Ukuran grid</string>
    <string name="grid_columns_option">%1$d kolom</string>
```

- [ ] **Step 3: Verify Android resources compile**

Run: `.\gradlew.bat :app:processDebugResources`
Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 4: Commit**

```bash
git add app/src/main/res/drawable/ic_grid_view.xml app/src/main/res/values/strings.xml
git commit -m "feat: add grid size icon and Indonesian strings"
```

---

### Task 5: Wire Dropdown Menu, Pinch-to-Zoom, Scale Preview, and Density Metrics into `GalleryScreen` and `MainActivity`

**Files:**
- Modify: `app/src/main/java/com/m3n54/photosync/ui/gallery/GalleryScreen.kt`
- Modify: `app/src/main/java/com/m3n54/photosync/MainActivity.kt`

**Interfaces:**
- Consumes:
  - `GalleryUiState.gridColumns`
  - `SyncSettings.MIN_GRID_COLUMNS`, `SyncSettings.MAX_GRID_COLUMNS`
  - `GridTileMetrics.forColumns(columns: Int)`
  - `Modifier.galleryPinchToResizeGrid(...)`
  - `R.drawable.ic_grid_view`, `R.string.action_grid_size`, `R.string.grid_columns_option`
  - `GalleryViewModel.setGalleryGridColumns(columns: Int)`
- Produces:
  - `GalleryScreen(..., onSetGridColumns: (Int) -> Unit = {}, ...)`

- [ ] **Step 1: Update imports and signature in `GalleryScreen.kt`**

Add imports:

```kotlin
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.graphics.graphicsLayer
import com.m3n54.photosync.data.local.SyncSettings
```

Add `onSetGridColumns: (Int) -> Unit = {},` parameter to `GalleryScreen`:

```kotlin
    onDismissBackupSummary: () -> Unit = {},
    onSetGridColumns: (Int) -> Unit = {},
    onOpenSettings: () -> Unit
```

Add state holders inside `GalleryScreen`:

```kotlin
    var showFreeUpDialog by remember { mutableStateOf(false) }
    var showGridMenu by remember { mutableStateOf(false) }
    var pinchPreviewTarget by remember { mutableFloatStateOf(1f) }
    val pinchPreviewScale by animateFloatAsState(
        targetValue = pinchPreviewTarget,
        animationSpec = tween(durationMillis = 120),
        label = "grid_pinch_preview_scale"
    )
    val gridState = rememberLazyGridState()
    var previousColumns by remember { mutableIntStateOf(uiState.gridColumns) }
    val tileMetrics = remember(uiState.gridColumns) {
        GridTileMetrics.forColumns(uiState.gridColumns)
    }

    LaunchedEffect(uiState.gridColumns) {
        if (uiState.gridColumns != previousColumns) {
            val anchorIndex = gridState.firstVisibleItemIndex
            previousColumns = uiState.gridColumns
            gridState.scrollToItem(anchorIndex)
        }
    }
```

- [ ] **Step 2: Add the `TopAppBar` grid size dropdown menu in `GalleryScreen.kt`**

Inside `TopAppBar`'s `actions = { ... }`, replace the block with:

```kotlin
                actions = {
                    if (uiState.selectedIds.isNotEmpty()) {
                        TextButton(onClick = onClearSelection) {
                            Text(stringResource(R.string.action_cancel_count, uiState.selectedIds.size))
                        }
                    } else {
                        Box {
                            IconButton(onClick = { showGridMenu = true }) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_grid_view),
                                    contentDescription = stringResource(R.string.action_grid_size)
                                )
                            }
                            DropdownMenu(
                                expanded = showGridMenu,
                                onDismissRequest = { showGridMenu = false }
                            ) {
                                (SyncSettings.MIN_GRID_COLUMNS..SyncSettings.MAX_GRID_COLUMNS).forEach { cols ->
                                    val isSelected = uiState.gridColumns == cols
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.grid_columns_option, cols)) },
                                        trailingIcon = if (isSelected) {
                                            {
                                                Icon(
                                                    imageVector = Icons.Default.Check,
                                                    contentDescription = null
                                                )
                                            }
                                        } else null,
                                        onClick = {
                                            showGridMenu = false
                                            onSetGridColumns(cols)
                                        }
                                    )
                                }
                            }
                        }
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(
                            Icons.Default.Settings,
                            contentDescription = stringResource(R.string.action_settings)
                        )
                    }
                }
```

- [ ] **Step 3: Update `LazyVerticalGrid` and `MediaGridTile` in `GalleryScreen.kt`**

Replace the `LazyVerticalGrid` block with:

```kotlin
            LazyVerticalGrid(
                state = gridState,
                columns = GridCells.Fixed(uiState.gridColumns),
                contentPadding = PaddingValues(tileMetrics.spacing),
                horizontalArrangement = Arrangement.spacedBy(tileMetrics.spacing),
                verticalArrangement = Arrangement.spacedBy(tileMetrics.spacing),
                modifier = Modifier
                    .weight(1f)
                    .galleryPinchToResizeGrid(
                        currentColumns = uiState.gridColumns,
                        onColumnsChanged = { nextCols ->
                            onSetGridColumns(nextCols)
                        },
                        onPreviewScaleChanged = { scale ->
                            pinchPreviewTarget = scale
                        }
                    )
                    .graphicsLayer {
                        scaleX = pinchPreviewScale
                        scaleY = pinchPreviewScale
                    }
            ) {
                uiState.groupedSections.forEach { section ->
                    item(
                        key = "header_${section.dateLabel}",
                        contentType = "date_header",
                        span = { GridItemSpan(maxLineSpan) }
                    ) {
                        Text(
                            text = section.dateLabel,
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp)
                        )
                    }
                    items(
                        items = section.items,
                        key = { it.media.mediaStoreId },
                        contentType = { "media_tile" }
                    ) { entry ->
                        val isSelected = entry.media.mediaStoreId in uiState.selectedIds
                        MediaGridTile(
                            entry = entry,
                            isSelected = isSelected,
                            metrics = tileMetrics,
                            modifier = Modifier.animateItem(),
                            onClick = {
                                if (uiState.selectedIds.isNotEmpty()) onToggleSelect(entry.media.mediaStoreId)
                                else onOpenViewer(entry.media)
                            },
                            onLongClick = { onToggleSelect(entry.media.mediaStoreId) }
                        )
                    }
                }
            }
```

Update `MediaGridTile` to accept `metrics: GridTileMetrics` and `modifier: Modifier = Modifier`:

```kotlin
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MediaGridTile(
    entry: MediaItemWithStatus,
    isSelected: Boolean,
    metrics: GridTileMetrics,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val context = LocalContext.current
    val request = remember(entry.media.contentUri, entry.media.isVideo) {
        ImageRequest.Builder(context)
            .data(entry.media.contentUri)
            .apply { if (entry.media.isVideo) videoFrameMillis(500) }
            .crossfade(true)
            .build()
    }
    val shape = RoundedCornerShape(metrics.cornerRadius)

    Box(
        modifier = modifier
            .aspectRatio(1f)
            .clip(shape)
            .then(
                if (isSelected) Modifier.border(metrics.selectionBorder, MaterialTheme.colorScheme.primary, shape)
                else Modifier
            )
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        AsyncImage(
            model = request,
            contentDescription = entry.media.displayName,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
        )
        if (entry.media.isVideo) {
            Icon(
                painter = painterResource(R.drawable.ic_play_circle),
                contentDescription = stringResource(R.string.label_video),
                tint = Color.White,
                modifier = Modifier.align(Alignment.Center).size(metrics.playIconSize)
            )
        }
        when (entry.status) {
            SyncStatus.UPLOADING -> Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(metrics.statusBadgePadding)
                    .background(Color.Black.copy(alpha = 0.6f), CircleShape)
                    .padding(2.dp)
            ) {
                CircularProgressIndicator(
                    strokeWidth = 2.dp,
                    color = Color.White,
                    modifier = Modifier.size(metrics.spinnerSize)
                )
            }
            SyncStatus.SYNCED -> Icon(
                Icons.Default.CheckCircle,
                contentDescription = stringResource(R.string.status_synced),
                tint = Color(0xFF10B981),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(metrics.statusBadgePadding)
                    .background(Color.Black.copy(alpha = 0.5f), CircleShape)
                    .size(metrics.statusBadgeSize)
            )
            SyncStatus.FAILED -> Icon(
                painter = painterResource(R.drawable.ic_error),
                contentDescription = stringResource(R.string.status_failed),
                tint = Color(0xFFEF4444),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(metrics.statusBadgePadding)
                    .background(Color.Black.copy(alpha = 0.5f), CircleShape)
                    .size(metrics.statusBadgeSize)
            )
            else -> Unit
        }
    }
}
```

- [ ] **Step 4: Wire `onSetGridColumns` in `MainActivity.kt`**

Inside `composable<GalleryRoute>` when calling `GalleryScreen(...)`:

```kotlin
                            onDismissBackupSummary = galleryVm::dismissBackupSummary,
                            onSetGridColumns = galleryVm::setGalleryGridColumns,
                            onOpenSettings = { navController.navigate(SettingsRoute) }
```

- [ ] **Step 5: Run full unit test suite and compile debug APK**

Run: `.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug`
Expected: `BUILD SUCCESSFUL` with all unit tests passing.

- [ ] **Step 6: Verify on device/emulator (manual QA checklist)**

- Launch app: gallery defaults to **3 kolom**.
- Tap grid icon in `TopAppBar`: dropdown shows `2 kolom`, `3 kolom` (checked), `4 kolom`, `5 kolom`.
- Select `5 kolom`: grid becomes denser with smaller badges/play icons; kill and reopen app → still `5 kolom`.
- Long-press a photo to enter multi-select: grid icon hides so `Batal (1)` has room; clear selection → grid icon returns.
- On the grid, scroll normally with 1 finger, tap a photo to open viewer, and long-press to select — no interference from pinch detector.
- Pinch out (spread 2 fingers) on the grid: light scale-up preview, steps down one column (`5 → 4`, `4 → 3`, `3 → 2`) while keeping approximate scroll position anchored.
- Pinch in (bring 2 fingers together): light scale-down preview, steps up one column (`2 → 3 → 4 → 5`).
- At `2 kolom` pinching further out (and at `5 kolom` pinching further in) gives subtle edge resistance without jumping or crashing.

- [ ] **Step 7: Commit**

```bash
git add app/src/main/java/com/m3n54/photosync/ui/gallery/GalleryScreen.kt app/src/main/java/com/m3n54/photosync/MainActivity.kt
git commit -m "feat: add top bar dropdown and pinch-to-zoom gallery grid sizing"
```

---

## Self-Review Checklist

- **Spec coverage:** Column range `2..5` default `3` (Tasks 1–2), persistence (Task 1), `TopAppBar` dropdown menu hidden during multi-select (Tasks 4–5), 2-finger pinch-to-zoom with light scale preview and smooth transition (Tasks 3 & 5), proportional tile badges/icons/spacing (Tasks 3 & 5), zero new deps (Task 4 uses `ic_grid_view.xml` + core `Icons.Default.Check`), Indonesian strings (Task 4).
- **No placeholders:** Every file path, method signature, test case, XML resource, and Compose block is concrete and complete.
- **Type consistency:** `SyncSettings.galleryGridColumns` (`Int`), `GalleryUiState.gridColumns` (`Int`), `GalleryViewModel.setGalleryGridColumns(Int)`, `GridPinchMath.onZoomDelta(...)`, `GridTileMetrics.forColumns(Int)`, `Modifier.galleryPinchToResizeGrid(...)`, and `GalleryScreen(..., onSetGridColumns: (Int) -> Unit = {}, ...)` match across all tasks.
- **Edge cases covered:** Out-of-range clamping on read/write, invalid/NaN/zero zoom deltas, min/max edge resistance, 1-finger pass-through, `rememberUpdatedState` so `pointerInput` doesn't cancel mid-pinch, `LaunchedEffect` scroll anchor preservation, hiding grid menu during multi-select.
