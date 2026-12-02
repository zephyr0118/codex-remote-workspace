package local.codex.remote

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountSwitchProtocolTest {
    @Test fun listSeparatesIdenticalLabelsAndKeepsUnknownQuotaUnknown() {
        val entries = JSONArray()
            .put(Json.of("id", "workspace-a", "label", "同一邮箱", "workspace", "个人"))
            .put(Json.of("id", "workspace-b", "label", "同一邮箱", "workspace", "团队", "available", false,
                "quota", Json.of("status", "stale", "ordinaryUsageAllowed", false, "windows",
                    JSONArray().put(Json.of("usedPercent", 98, "windowMinutes", 300, "resetsAt", 1_800_000_000)))))
        val accounts = DesktopAccounts.from(Json.of("currentId", "workspace-a", "accounts", entries))
        assertEquals("个人", accounts.current?.workspace)
        assertNull(accounts.current?.usageAllowed)
        val team = accounts.accounts.last()
        assertFalse(team.available)
        assertEquals(false, team.usageAllowed)
        assertEquals(QuotaWindow(98, 300, 1_800_000_000), team.windows.single())
    }

    @Test fun aDifferentOrMalformedReceiptCannotResolveThePendingOperation() {
        val success = Json.of("requestId", "one-host-operation", "state", "succeeded", "currentId", "target")
        assertNull(AccountSwitchReceipt.from(success, "another-host-operation"))
        assertEquals("target", AccountSwitchReceipt.from(success, "one-host-operation")?.currentId)
        assertNull(AccountSwitchReceipt.from(Json.of("requestId", "one-host-operation", "state", "accepted"), "one-host-operation"))
    }

    @Test fun restartedDesktopCanConfirmTheNativeIdentityOfAnOpaqueCockpitSelection() {
        val row = PendingAccountSwitch("operation-a", "catalog-target", "old-account", AccountContinuation())
        val received = AccountSwitchReceipt("operation-a", "succeeded", "native-account", "", "catalog-target")
        assertEquals("native-account", received.confirmedAccountFor(row))
        assertNull(received.copy(currentId = "old-account").confirmedAccountFor(row))
        assertNull(received.copy(targetId = "different-target").confirmedAccountFor(row))
        assertNull(received.copy(state = "pending").confirmedAccountFor(row))
    }

    @Test fun pendingOperationRoundTripsWithoutAChatDraftOrAccountCredential() {
        val original = PendingAccountSwitch("223189e3-cb33-42bd-a051-d816f3cfd125", "target", null,
            AccountContinuation("original-chat", "original-project"), "original-account-scope")
        val stored = original.json()
        assertEquals(original, PendingAccountSwitch.from(JSONObject(stored.toString())))
        assertTrue(stored.isNull("expected"))
        assertEquals(setOf("id", "target", "expected", "thread", "project", "scope"), stored.keys().asSequence().toSet())
        assertNull(PendingAccountSwitch.from(Json.of("id", "invalid-operation", "target", "target")))
    }

    @Test fun quotaShortcutOnlyUsesExplicitUsageLimitErrors() {
        assertTrue(isUsageLimitError("usageLimitExceeded"))
        assertTrue(isUsageLimitError("INSUFFICIENT_QUOTA"))
        assertFalse(isUsageLimitError("rateLimitExceeded", "try again later"))
        assertFalse(isUsageLimitError("contextWindowExceeded"))
    }
}
