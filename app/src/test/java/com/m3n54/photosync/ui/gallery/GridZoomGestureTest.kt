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
