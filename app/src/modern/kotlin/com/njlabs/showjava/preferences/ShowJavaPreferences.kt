package com.njlabs.showjava.preferences

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.datastore.preferences.SharedPreferencesMigration
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.njlabs.showjava.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.IOException

private val themeKey = stringPreferencesKey("theme")
private val legacyDarkMode = booleanPreferencesKey("darkMode")
private val showSystemAppsKey = booleanPreferencesKey("showSystemApps")
private val Context.showJavaPreferences by preferencesDataStore(
    name = "show_java_preferences",
    produceMigrations = { context ->
        listOf(SharedPreferencesMigration(context, "user_preferences", setOf(legacyDarkMode.name, showSystemAppsKey.name)))
    },
)

internal enum class AppTheme(val label: Int) {
    SYSTEM(R.string.theme_system),
    LIGHT(R.string.theme_light),
    DARK(R.string.theme_dark),
}

internal data class PreferencesUiState(
    val theme: AppTheme = AppTheme.SYSTEM,
    val showSystemApps: Boolean = false,
)

internal class PreferencesViewModel(application: Application) : AndroidViewModel(application) {
    private val store = application.showJavaPreferences
    private val mutableWriteFailed = MutableStateFlow(false)
    val writeFailed = mutableWriteFailed.asStateFlow()
    val preferences = store.data
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }
        .map { preferences ->
            val values = preferences.asMap()
            val theme = AppTheme.entries.firstOrNull { it.name == values[themeKey] }
                ?: when (values[legacyDarkMode]) {
                    true -> AppTheme.DARK
                    false -> AppTheme.LIGHT
                    else -> AppTheme.SYSTEM
                }
            PreferencesUiState(theme, values[showSystemAppsKey] == true)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PreferencesUiState())

    fun setTheme(theme: AppTheme) = write { store.edit { it[themeKey] = theme.name } }

    fun setShowSystemApps(showSystemApps: Boolean) = write {
        store.edit { it[showSystemAppsKey] = showSystemApps }
    }

    private fun write(change: suspend () -> Unit) {
        viewModelScope.launch {
            mutableWriteFailed.value = false
            try {
                change()
            } catch (_: IOException) {
                mutableWriteFailed.value = true
            }
        }
    }
}
