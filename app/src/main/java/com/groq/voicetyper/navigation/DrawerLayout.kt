package com.groq.voicetyper.navigation

/**
 * Sizing policy for the adaptive sidebar: a modal overlay on phones, a pinned
 * sidebar on expanded windows.
 *
 * Deliberately free of Compose types (plain dp numbers) so the invariants
 * that keep the dashboard from being covered by the sidebar can be
 * unit-tested on the JVM — see [DrawerLayoutTest].
 */
internal object DrawerLayout {

    /**
     * M3 WindowWidthSizeClass Expanded breakpoint. At/above this viewport
     * width the sidebar is pinned open as a permanent drawer (tablet,
     * landscape, desktop); below it the sidebar is a modal overlay that stays
     * hidden until the menu button opens it.
     */
    const val EXPANDED_WIDTH_BREAKPOINT_DP: Int = 840

    /**
     * Fixed width of the pinned sidebar. Must stay inside Material3's legal
     * sheet range (240dp..360dp) or PermanentDrawerSheet's own sizeIn()
     * silently overrides it.
     */
    const val PERMANENT_DRAWER_WIDTH_DP: Int = 320

    /**
     * Where the Material3 version this app pins (1.2.0, via Compose BOM
     * 2024.02.02) parks a closed ModalNavigationDrawer sheet: a hard-coded
     * −NavigationDrawerTokens.ContainerWidth (360dp, exposed as
     * DrawerDefaults.MaximumDrawerWidth) whatever the sheet's real width is.
     * A sheet wider than this can therefore never be hidden — its right edge
     * stays on screen and covers the left edge of the dashboard.
     *
     * Later Material3 versions derive the closed anchor from the measured
     * sheet instead; the cap is harmless there and keeps the sheet compact.
     */
    const val MODAL_DRAWER_CLOSED_ANCHOR_DP: Int = 360

    /** Share of the viewport the modal sheet takes on a phone. */
    const val MODAL_DRAWER_WIDTH_FRACTION: Float = 0.80f

    /** True when the viewport is wide enough to pin the sidebar open. */
    fun usesPermanentDrawer(viewportWidthDp: Float): Boolean =
        viewportWidthDp >= EXPANDED_WIDTH_BREAKPOINT_DP

    /**
     * Width of the modal sheet: [MODAL_DRAWER_WIDTH_FRACTION] of the
     * viewport, capped at the offset a closed drawer is parked at so the
     * closed drawer is always completely off-screen.
     *
     * [closedAnchorDp] is the library's own anchor
     * (DrawerDefaults.MaximumDrawerWidth); it is a parameter so the sheet
     * follows the library if that token ever moves, and so the cap can be
     * tested against other anchors.
     */
    fun modalDrawerWidthDp(
        viewportWidthDp: Float,
        closedAnchorDp: Float = MODAL_DRAWER_CLOSED_ANCHOR_DP.toFloat(),
    ): Float = (viewportWidthDp * MODAL_DRAWER_WIDTH_FRACTION)
        .coerceAtMost(closedAnchorDp)
}
