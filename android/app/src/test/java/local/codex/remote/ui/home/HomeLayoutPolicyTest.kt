package local.codex.remote.ui.home

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeLayoutPolicyTest {
    @Test fun compactMenusRespectThePaneWidthAndFontSize() {
        assertTrue(needsCompactHomeBar(320f, 1f))
        assertTrue(needsCompactHomeBar(840f * .37f, 1f))
        assertFalse(needsCompactHomeBar(393f, 1f))
        assertTrue(needsCompactHomeBar(393f, 1.3f))
        assertFalse(needsCompactHomeBar(640f, 2f))
    }

    @Test fun drawerToolsScrollOnShortScreensAndWithLargeType() {
        assertTrue(scrollDrawerTools(320f, 1f))
        assertFalse(scrollDrawerTools(560f, 1f))
        assertTrue(scrollDrawerTools(560f, 2f))
        assertFalse(scrollDrawerTools(740f, 2f))
    }
}
