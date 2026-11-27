package local.codex.remote.data.local

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ThemeMode { SYSTEM, DARK, LIGHT }

class PreferencesStore private constructor(context: Context) {
    private val settings = context.getSharedPreferences("remote-workspace-preferences", Context.MODE_PRIVATE)
    private val selectedTheme = MutableStateFlow(
        ThemeMode.entries.firstOrNull { it.name == settings.getString(THEME_MODE, null) } ?: ThemeMode.SYSTEM,
    )

    val themeMode: StateFlow<ThemeMode> = selectedTheme.asStateFlow()

    fun setThemeMode(mode: ThemeMode) {
        if (selectedTheme.value == mode) return
        settings.edit().putString(THEME_MODE, mode.name).apply()
        selectedTheme.value = mode
    }

    companion object {
        private const val THEME_MODE = "theme-mode"
        @Volatile private var instance: PreferencesStore? = null

        @JvmStatic
        fun get(context: Context): PreferencesStore = instance ?: synchronized(this) {
            instance ?: PreferencesStore(context.applicationContext).also { instance = it }
        }
    }
}
