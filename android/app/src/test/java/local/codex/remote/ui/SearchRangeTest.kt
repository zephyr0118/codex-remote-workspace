package local.codex.remote.ui

import local.codex.remote.ui.search.SearchRange
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchRangeTest {
    @Test fun failedRangeCanRetryIndependentlyAndCursorLoopsStop() {
        val active = SearchRange().advance("first").advance("second")
        val archived = SearchRange().copy(failure = true)
        assertTrue(active.canLoad(retry = false))
        assertFalse(active.canLoad(retry = true))
        assertFalse(archived.canLoad(retry = false))
        assertTrue(archived.canLoad(retry = true))
        assertNull(active.advance("first").cursor)
    }
}
