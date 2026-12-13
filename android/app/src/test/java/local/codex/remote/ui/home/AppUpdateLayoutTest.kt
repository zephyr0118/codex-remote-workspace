package local.codex.remote.ui.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateLayoutTest {
    @Test
    fun narrowAndLargeTypeUseSeparateFullWidthButtons() {
        assertTrue(stackUpdateActions(304f, 1f))
        assertTrue(stackUpdateActions(380f, 1.3f))
        assertTrue(stackUpdateActions(520f, 2f))
        assertFalse(stackUpdateActions(360f, 1f))
    }

    @Test
    fun recoveryPreservesVerificationFailureAndDoesNotEchoNetworkErrorDetails() {
        val mismatch = "签名证书与当前应用不一致，已拒绝安装。"
        assertEquals(mismatch, updateFailureMessage(IllegalStateException(mismatch)))
        val timeout = updateFailureMessage(java.net.SocketTimeoutException("internal host"))
        assertTrue(timeout.contains("超时"))
        assertFalse(timeout.contains("internal host"))
        assertFalse(updateFailureMessage(IllegalArgumentException("private data")).contains("private data"))
    }
}
