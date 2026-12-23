package com.m3n54.photosync.ui.gallery

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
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
        val clampedColumns = currentColumns.coerceIn(minColumns, maxColumns)
        if (!zoomChange.isFinite() || zoomChange <= 0f) {
            return GridPinchResult(
                nextState = state,
                newColumns = null,
                previewScale = previewScaleFor(state.accumulatedZoom, clampedColumns, minColumns, maxColumns)
            )
        }

        val rawNextZoom = (state.accumulatedZoom * zoomChange).coerceIn(0.5f, 2.0f)
        val nextZoom = when {
            clampedColumns <= minColumns -> minOf(rawNextZoom, ZOOM_IN_THRESHOLD)
            clampedColumns >= maxColumns -> maxOf(rawNextZoom, ZOOM_OUT_THRESHOLD)
            else -> rawNextZoom
        }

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
        fun forColumns(columns: Int): GridTileMetrics =
            when (columns.coerceIn(SyncSettings.MIN_GRID_COLUMNS, SyncSettings.MAX_GRID_COLUMNS)) {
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
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            var pinchState = GridPinchState()
            var isPinching = false
            var hadPinch = false
            var gestureColumns = latestColumns

            do {
                val event = awaitPointerEvent(pass = PointerEventPass.Initial)
                val pressedCount = event.changes.count { it.pressed }
                if (pressedCount >= 2) {
                    if (!isPinching && !hadPinch) {
                        gestureColumns = latestColumns
                    }
                    isPinching = true
                    hadPinch = true
                    val zoomChange = event.calculateZoom()
                    if (zoomChange != 1f) {
                        val result = GridPinchMath.onZoomDelta(
                            state = pinchState,
                            currentColumns = gestureColumns,
                            zoomChange = zoomChange,
                            minColumns = minColumns,
                            maxColumns = maxColumns
                        )
                        pinchState = result.nextState
                        latestOnPreviewScaleChanged(result.previewScale)
                        val updated = result.newColumns
                        if (updated != null && updated != gestureColumns) {
                            gestureColumns = updated
                            latestOnColumnsChanged(updated)
                        }
                    }
                    event.changes.forEach { it.consume() }
                } else if (isPinching) {
                    pinchState = GridPinchState()
                    isPinching = false
                    latestOnPreviewScaleChanged(1f)
                    event.changes.forEach { it.consume() }
                } else if (hadPinch) {
                    event.changes.forEach { it.consume() }
                }
            } while (event.changes.any { it.pressed })

            if (isPinching || hadPinch) {
                latestOnPreviewScaleChanged(1f)
            }
        }
    }
}
