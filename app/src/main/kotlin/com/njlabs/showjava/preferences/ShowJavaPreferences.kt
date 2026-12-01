package com.njlabs.showjava.preferences

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.datastore.preferences.SharedPreferencesMigration
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.njlabs.showjava.R
import com.njlabs.showjava.jobs.JobEngine
import com.njlabs.showjava.storage.InputFormat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.IOException

private val themeKey = stringPreferencesKey("theme")
private val legacyDarkMode = booleanPreferencesKey("darkMode")
private val showSystemAppsKey = booleanPreferencesKey("showSystemApps")
private val codeTextSizeKey = intPreferencesKey("codeTextSize")
private val wrapLinesKey = booleanPreferencesKey("wrapLines")
private val lineNumbersKey = booleanPreferencesKey("lineNumbers")
private val syntaxHighlightingKey = booleanPreferencesKey("syntaxHighlighting")
private val defaultJarEngineKey = stringPreferencesKey("defaultJarEngine")
private val defaultDeobfuscationKey = booleanPreferencesKey("defaultDeobfuscation")
private val showWorkerMemoryKey = booleanPreferencesKey("showWorkerMemory")
private const val DEFAULT_CODE_TEXT_SIZE = 12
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

internal val codeTextSizes = listOf(8, 10, 12, 14, 16)

internal data class ReaderPreferences(
    val textSize: Int = DEFAULT_CODE_TEXT_SIZE,
    val wrapLines: Boolean = true,
    val lineNumbers: Boolean = true,
    val syntaxHighlighting: Boolean = true,
)

internal data class PreferencesUiState(
    val theme: AppTheme = AppTheme.SYSTEM,
    val showSystemApps: Boolean = false,
    val reader: ReaderPreferences = ReaderPreferences(),
    val defaultJarEngine: JobEngine = JobEngine.CFR,
    val showWorkerMemory: Boolean = false,
    val defaultDeobfuscation: Boolean = false,
)

internal class PreferencesViewModel(application: Application) : AndroidViewModel(application) {
    private val store = application.showJavaPreferences
    private val mutableWriteFailed = MutableStateFlow(false)
    val writeFailed = mutableWriteFailed.asStateFlow()
    private val storedPreferences = store.data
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
            val engine = JobEngine.entries.firstOrNull {
                it.name == values[defaultJarEngineKey] && it.supports(InputFormat.JAR)
            } ?: JobEngine.CFR
            PreferencesUiState(
                theme = theme,
                showSystemApps = values[showSystemAppsKey] == true,
                reader = ReaderPreferences(
                    textSize = (values[codeTextSizeKey] as? Int)
                        ?.coerceAtMost(codeTextSizes.last())
                        ?.takeIf { it in codeTextSizes }
                        ?: DEFAULT_CODE_TEXT_SIZE,
                    wrapLines = values[wrapLinesKey] != false,
                    lineNumbers = values[lineNumbersKey] != false,
                    syntaxHighlighting = values[syntaxHighlightingKey] != false,
                ),
                defaultJarEngine = engine,
                showWorkerMemory = values[showWorkerMemoryKey] == true,
                defaultDeobfuscation = values[defaultDeobfuscationKey] == true,
            )
        }
    val preferences = storedPreferences.stateIn(viewModelScope, SharingStarted.Eagerly, PreferencesUiState())

    suspend fun readPreferences(): PreferencesUiState = storedPreferences.first()

    fun setTheme(theme: AppTheme) = write { store.edit { it[themeKey] = theme.name } }

    fun setShowSystemApps(showSystemApps: Boolean) = write {
        store.edit { it[showSystemAppsKey] = showSystemApps }
    }

    fun setCodeTextSize(size: Int) {
        if (size in codeTextSizes) write { store.edit { it[codeTextSizeKey] = size } }
    }

    fun setWrapLines(enabled: Boolean) = write { store.edit { it[wrapLinesKey] = enabled } }

    fun setLineNumbers(enabled: Boolean) = write { store.edit { it[lineNumbersKey] = enabled } }

    fun setSyntaxHighlighting(enabled: Boolean) = write { store.edit { it[syntaxHighlightingKey] = enabled } }

    fun setDefaultJarEngine(engine: JobEngine) {
        if (engine.supports(InputFormat.JAR)) write { store.edit { it[defaultJarEngineKey] = engine.name } }
    }

    fun setShowWorkerMemory(enabled: Boolean) = write { store.edit { it[showWorkerMemoryKey] = enabled } }

    fun setDefaultDeobfuscation(enabled: Boolean) = write { store.edit { it[defaultDeobfuscationKey] = enabled } }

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
