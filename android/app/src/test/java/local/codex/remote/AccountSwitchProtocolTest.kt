package local.codex.remote

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountSwitchProtocolTest {
    @Test fun sharedWorkspaceKeepsIdentityFencesAndRequiresBothFlags() {
        val flags = Json.of("accountSwitch", true, "localThreadHistory", true, "localThreadControl", true)
        val first = Json.of("epoch", "first", "accountScope", "account-A", "features", flags)
        val next = Json.of("epoch", "next", "accountScope", "account-B", "features", flags)
        assertEquals(WorkspaceConnection.contentScopeFromStatus(first), WorkspaceConnection.contentScopeFromStatus(next))
        assertTrue(WorkspaceConnection.sessionChanged("first", "account-A", next))
        assertTrue(DesktopAccounts.from(flags).localThreadControl)
        assertNull(WorkspaceConnection.contentScopeFromStatus(Json.of("features", flags)))
        for (key in listOf("localThreadHistory", "localThreadControl")) {
            flags.put(key, "true")
            assertEquals("account-A", WorkspaceConnection.contentScopeFromStatus(first))
            assertFalse(DesktopAccounts.from(flags).localThreadControl)
            flags.put(key, true)
        }
        flags.remove("localThreadControl")
        assertEquals("account-B", WorkspaceConnection.contentScopeFromStatus(next))
    }

    @Test fun historyScopeRequiresAnExplicitBooleanFromTheSelectedComputer() {
        assertNull(DesktopAccounts.from(JSONObject()).localThreadHistory)
        assertNull(DesktopAccounts.from(Json.of("localThreadHistory", "true")).localThreadHistory)
        for (enabled in listOf(true, false)) {
            assertEquals(enabled, DesktopAccounts.from(Json.of("localThreadHistory", enabled)).localThreadHistory)
        }
    }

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

    @Test fun distinguishesWorkerHealthFromQuotaAndNativeAvailability() {
        val entries = JSONArray()
            .put(Json.of("id", "a", "available", true))
            .put(Json.of("id", "b", "available", false, "reason", "WORKER_OFFLINE",
                "quota", Json.of("windows", JSONArray().put(Json.of("usedPercent", 0)))))
            .put(Json.of("id", "c", "available", true, "reason", "AMBIGUOUS"))
            .put(Json.of("id", "d", "available", false))
        val catalog = DesktopAccounts.from(Json.of("accounts", entries, "service", "WORKER_OFFLINE"))
        assertTrue(catalog.retryable)
        assertTrue(catalog.accounts.first().available)
        assertEquals(0, catalog.accounts[1].windows.single().usedPercent)
        assertEquals("WORKER_OFFLINE", catalog.accounts[1].reason)
        assertTrue(catalog.accounts.drop(1).none { it.available })
        assertTrue(catalog.accounts.last().reason.isEmpty())
        assertFalse(catalog.copy(service = "CLI_MISSING").retryable)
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

    @Test fun silentRelayPeerReplacementAndDesktopOwnerChangesInvalidateOldSession() {
        val status = Json.of("epoch", "bridge-1", "accountScope", "account-A")
        assertFalse(WorkspaceConnection.sessionChanged("bridge-1", "account-A", status))
        assertTrue(WorkspaceConnection.sessionChanged("bridge-0", "account-A", status))
        assertTrue(WorkspaceConnection.sessionChanged("bridge-1", "account-B", status))
        val signedOut = Json.of("epoch", "bridge-1", "features", Json.of("accountSwitch", true))
        assertTrue(WorkspaceConnection.sessionChanged("bridge-1", "account-A", signedOut))
        assertFalse(WorkspaceConnection.sessionChanged("bridge-1", null, signedOut))
        assertFalse(WorkspaceConnection.sessionChanged("bridge-1", "account-A", JSONObject()))
    }

    @Test fun quotaShortcutOnlyUsesExplicitUsageLimitErrors() {
        assertTrue(isUsageLimitError("usageLimitExceeded"))
        assertTrue(isUsageLimitError("INSUFFICIENT_QUOTA"))
        assertFalse(isUsageLimitError("rateLimitExceeded", "try again later"))
        assertFalse(isUsageLimitError("contextWindowExceeded"))
    }

    @Test fun bridgeClockAndSeparateWindowsSurvivePhoneSkew() {
        val boundary = 1798250400L
        val windows = JSONArray().put(Json.of("usedPercent",97.2,"resetsAt",boundary*1000))
            .put(Json.of("usedPercent",39,"resetsAt",boundary+86400))
            .put(Json.of("resetsAt",0))
        val catalog = DesktopAccounts.from(Json.of("bridgeNowMs",boundary*1000-60000,
            "accounts",JSONArray().put(Json.of("id","a","quota",Json.of("windows",windows)))))
        val rows = catalog.accounts.single().windows
        assertEquals(98,rows[0].usedPercent)
        assertEquals(false,rows[0].expired(catalog.now(catalog.receivedTick)))
        val after = catalog.now(catalog.receivedTick+61000000000L)
        assertEquals(true,rows[0].expired(after))
        assertEquals(false,rows[1].expired(after))
        assertEquals(null,rows[2].usedPercent)
        assertEquals(null,rows[2].resetsAt)
    }
}
