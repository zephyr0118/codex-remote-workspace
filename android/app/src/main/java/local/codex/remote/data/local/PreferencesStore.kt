package local.codex.remote.data.local

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ThemeMode(val label: String) { SYSTEM("系统"), LIGHT("浅色"), DARK("深色"), OLED("纯黑 OLED") }
enum class AccentMode(val label: String) { COBALT("钴蓝"), EMERALD("翡翠"), INDIGO("靛紫"), AMBER("琥珀") }
enum class ReadingScale(val label: String, val scale: Float) { COMPACT("紧凑", .92f), STANDARD("标准", 1f), COMFORTABLE("舒适", 1.12f) }
enum class CodeScale(val points: Float) { SMALL(11.5f), STANDARD(12.5f), LARGE(14f) }

data class AppearancePreferences(
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val accent: AccentMode = AccentMode.COBALT,
    val reading: ReadingScale = ReadingScale.STANDARD,
    val code: CodeScale = CodeScale.STANDARD,
    val dismissKeyboardAfterSend: Boolean = true,
    val keepScreenWhileRunning: Boolean = false,
)

class PreferencesStore private constructor(context: Context) {
    private val settings = context.getSharedPreferences("remote-workspace-preferences", Context.MODE_PRIVATE)
    private val selectedAppearance = MutableStateFlow(AppearancePreferences(
        theme = readEnum("theme-mode", ThemeMode.SYSTEM),
        accent = readEnum("accent-mode", AccentMode.COBALT),
        reading = readEnum("reading-scale", ReadingScale.STANDARD),
        code = readEnum("code-scale", CodeScale.STANDARD),
        dismissKeyboardAfterSend = settings.getBoolean("dismiss-keyboard-after-send", true),
        keepScreenWhileRunning = settings.getBoolean("keep-screen-running", false),
    ))
    val appearance: StateFlow<AppearancePreferences> = selectedAppearance.asStateFlow()
    private val templates = MutableStateFlow(decodePromptTemplates(settings.getString("custom-prompts-v1", "[]").orEmpty()))
    val customPrompts: StateFlow<List<PromptTemplate>> = templates.asStateFlow()
    private val keepConnection = MutableStateFlow(settings.getBoolean(BACKGROUND_CONNECTION, false))
    val backgroundConnection: StateFlow<Boolean> = keepConnection.asStateFlow()
    private val hideNotificationDetails = MutableStateFlow(settings.getBoolean("private-notifications", true))
    val privateNotifications: StateFlow<Boolean> = hideNotificationDetails.asStateFlow()
    private val allowNotificationActions = MutableStateFlow(settings.getBoolean("approval-shortcuts", false))
    val approvalShortcuts: StateFlow<Boolean> = allowNotificationActions.asStateFlow()
    private val compressPhotoUploads = MutableStateFlow(settings.getBoolean("compress-photo-uploads", true))
    val compressImages: StateFlow<Boolean> = compressPhotoUploads.asStateFlow()

    fun setCompressImages(enabled: Boolean) {
        if (compressPhotoUploads.value == enabled) return
        settings.edit().putBoolean("compress-photo-uploads", enabled).apply()
        compressPhotoUploads.value = enabled
    }

    fun setApprovalShortcuts(enabled: Boolean) {
        settings.edit().putBoolean("approval-shortcuts", enabled).apply()
        allowNotificationActions.value = enabled
    }

    fun setPrivateNotifications(enabled: Boolean) {
        if (hideNotificationDetails.value == enabled) return
        settings.edit().putBoolean("private-notifications", enabled).apply()
        hideNotificationDetails.value = enabled
    }

    private inline fun <reified T : Enum<T>> readEnum(key: String, fallback: T): T {
        val name = settings.getString(key, null)
        return enumValues<T>().firstOrNull { it.name == name } ?: fallback
    }

    fun setAppearance(value: AppearancePreferences) {
        if (selectedAppearance.value == value) return
        settings.edit().putString("theme-mode", value.theme.name).putString("accent-mode", value.accent.name)
            .putString("reading-scale", value.reading.name).putString("code-scale", value.code.name)
            .putBoolean("dismiss-keyboard-after-send", value.dismissKeyboardAfterSend)
            .putBoolean("keep-screen-running", value.keepScreenWhileRunning).apply()
        selectedAppearance.value = value
    }

    fun setCustomPrompts(value: List<PromptTemplate>) {
        val next = value.take(40).toList()
        if (templates.value == next) return
        settings.edit().putString("custom-prompts-v1", encodePromptTemplates(next)).apply()
        templates.value = next
    }

    fun setBackgroundConnection(enabled: Boolean) {
        if (keepConnection.value == enabled) return
        settings.edit().putBoolean(BACKGROUND_CONNECTION, enabled).apply()
        keepConnection.value = enabled
    }

    companion object {
        private const val BACKGROUND_CONNECTION = "background-connection"
        @Volatile private var instance: PreferencesStore? = null

        @JvmStatic
        fun get(context: Context): PreferencesStore = instance ?: synchronized(this) {
            instance ?: PreferencesStore(context.applicationContext).also { instance = it }
        }
    }
}
