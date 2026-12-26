package local.codex.remote.ui.chat

import local.codex.remote.data.model.ResponseSpeed
import org.json.JSONObject

/** The model and effort are independent of the optional speed override. */
internal fun applyTurnSettings(args: JSONObject, model: String, effort: String, speed: ResponseSpeed,
    speedControl: Boolean, fastTier: String?): String {
    if (model.isNotBlank()) {
        args.put("model", model)
        if (effort.isNotBlank()) args.put("effort", effort)
    }
    if (speed == ResponseSpeed.DESKTOP) return ""
    if (!speedControl) return "已保留模型和推理设置，速度沿用桌面。"
    val fast = speed == ResponseSpeed.FAST
    val tier = fastTier?.takeIf { fast && (it == "fast" || it == "priority") }
    args.put("serviceTier", tier ?: "default")
    return if (fast && tier == null) "未能确认 Fast 支持，已用标准速度发送，模型和推理设置不变。" else ""
}
