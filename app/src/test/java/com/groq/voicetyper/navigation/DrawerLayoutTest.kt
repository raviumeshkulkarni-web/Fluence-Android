package com.groq.voicetyper.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sidebar sizing invariants.
 *
 * Regression guarded here: the modal sheet used to be 80% of the viewport
 * while Material3 parks a closed ModalNavigationDrawer at a hard-coded
 * −360dp, so on every window wider than 450dp the "closed" drawer left a
 * strip of sidebar on screen that covered the left edge of the dashboard.
 */
class DrawerLayoutTest {

    // 360/390/430 are the phone widths the fix was asked to cover; the rest
    // are the wider-but-still-mobile windows (small display size, foldables,
    // landscape) where the sheet used to exceed the closed anchor.
    private val mobileWidths = listOf(360f, 390f, 430f, 450f, 480f, 520f, 540f, 600f, 720f, 800f)
    private val desktopWidths = listOf(840f, 1024f, 1280f, 1920f)

    @Test
    fun mobileWidthsUseTheModalDrawer() {
        mobileWidths.forEach { width ->
            assertFalse("$width dp must not pin the sidebar", DrawerLayout.usesPermanentDrawer(width))
        }
    }

    @Test
    fun desktopWidthsPinTheSidebar() {
        desktopWidths.forEach { width ->
            assertTrue("$width dp must pin the sidebar", DrawerLayout.usesPermanentDrawer(width))
        }
    }

    @Test
    fun closedModalDrawerIsCompletelyOffScreen() {
        mobileWidths.forEach { width ->
            val sheet = DrawerLayout.modalDrawerWidthDp(width)
            val closedRightEdge = sheet - DrawerLayout.MODAL_DRAWER_CLOSED_ANCHOR_DP
            assertTrue(
                "closed drawer still covers $closedRightEdge dp of a $width dp dashboard",
                closedRightEdge <= 0f
            )
        }
    }

    @Test
    fun openModalDrawerIsCompact() {
        mobileWidths.forEach { width ->
            val sheet = DrawerLayout.modalDrawerWidthDp(width)
            assertTrue("sheet must fit inside the viewport", sheet in 0f..width)
            assertTrue(
                "sheet must take at most 80% of a $width dp viewport",
                sheet <= width * DrawerLayout.MODAL_DRAWER_WIDTH_FRACTION
            )
        }
    }

    @Test
    fun modalDrawerKeepsThePhoneProportion() {
        assertEquals(288f, DrawerLayout.modalDrawerWidthDp(360f), 0.01f)
        assertEquals(312f, DrawerLayout.modalDrawerWidthDp(390f), 0.01f)
        assertEquals(344f, DrawerLayout.modalDrawerWidthDp(430f), 0.01f)
        // The reported layout (~520dp): 80% would be 416dp and leave 56dp of
        // sidebar on screen when closed; the cap keeps it hidden.
        assertEquals(360f, DrawerLayout.modalDrawerWidthDp(520f), 0.01f)
    }

    @Test
    fun modalDrawerFollowsTheLibraryAnchor() {
        // Navigation passes DrawerDefaults.MaximumDrawerWidth; if a future
        // Material3 moves the closed anchor, the sheet follows it.
        assertEquals(300f, DrawerLayout.modalDrawerWidthDp(400f, closedAnchorDp = 300f), 0.01f)
        assertEquals(288f, DrawerLayout.modalDrawerWidthDp(360f, closedAnchorDp = 300f), 0.01f)
    }

    @Test
    fun pinnedSidebarIsFixedWidthInsideTheLibraryRange() {
        // PermanentDrawerSheet clamps its sheet to 240dp..360dp.
        assertTrue(DrawerLayout.PERMANENT_DRAWER_WIDTH_DP in 240..360)
        // The dashboard keeps the rest of the window.
        desktopWidths.forEach { width ->
            assertTrue(width - DrawerLayout.PERMANENT_DRAWER_WIDTH_DP >= 360f)
        }
    }
}
