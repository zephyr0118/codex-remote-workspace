package local.codex.remote.ui.chat

import local.codex.remote.data.model.ResponseSpeed
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TurnSettingsTest {
    @Test fun advertisedEffortLabelsNeverReplaceTheWireValues() {
        for ((id, label) in listOf("persistent" to "持续", "ultra" to "超强", "future" to "future")) {
            assertEquals(label, chatEffortLabel(id))
            for (speed in ResponseSpeed.entries) {
                val args = JSONObject()
                applyTurnSettings(args, "gpt-6.3-astra", id, speed, true, "priority")
                assertEquals(id, args.getString("effort"))
                assertEquals("gpt-6.3-astra", args.getString("model"))
            }
        }
    }

    @Test fun restoredSelectionSurvivesMissingCatalogAndOldBridge() {
        for (enabled in listOf(false, true)) {
            val args = JSONObject()
            val notice = applyTurnSettings(args, "gpt-6.3-astra", "high", ResponseSpeed.FAST, enabled, null)
            assertEquals("gpt-6.3-astra", args.getString("model"))
            assertEquals("high", args.getString("effort"))
            assertTrue(notice.isNotBlank())
            if (enabled) assertEquals("default", args.getString("serviceTier")) else assertFalse(args.has("serviceTier"))
        }
    }

    @Test fun useExactAdvertisedTierAndRespectDesktopSelection() {
        for (tier in listOf("priority", "fast")) {
            val args = JSONObject()
            assertEquals("", applyTurnSettings(args, "test", "medium", ResponseSpeed.FAST, true, tier))
            assertEquals(tier, args.getString("serviceTier"))
        }
        val empty = JSONObject()
        applyTurnSettings(empty, "", "", ResponseSpeed.DESKTOP, true, null)
        assertEquals(0, empty.length())
    }
}
