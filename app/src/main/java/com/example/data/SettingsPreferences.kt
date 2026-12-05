package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.model.PromptLanguage
import com.example.model.VideoDurationOption
import com.example.model.VideoResolution
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.vidCraftDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "vidcraft_settings"
)

data class AppSettings(
    val preferredLanguage: PromptLanguage = PromptLanguage.EN,
    val defaultDuration: VideoDurationOption = VideoDurationOption.THIRTY_SECONDS,
    val defaultResolution: VideoResolution = VideoResolution.HD_1080P,
    val autoSaveToGallery: Boolean = false
)

class SettingsPreferences(private val context: Context) {
    private val appContext = context.applicationContext

    private object Keys {
        val PREFERRED_LANGUAGE = stringPreferencesKey("preferred_language")
        val DEFAULT_DURATION_SECONDS = intPreferencesKey("default_duration_seconds")
        val DEFAULT_RESOLUTION = stringPreferencesKey("default_resolution")
        val AUTO_SAVE_GALLERY = booleanPreferencesKey("auto_save_gallery")
    }

    val settingsFlow: Flow<AppSettings> = appContext.vidCraftDataStore.data.map { prefs ->
        AppSettings(
            preferredLanguage = PromptLanguage.fromRaw(prefs[Keys.PREFERRED_LANGUAGE]),
            defaultDuration = VideoDurationOption.fromSeconds(
                prefs[Keys.DEFAULT_DURATION_SECONDS] ?: 30
            ),
            defaultResolution = VideoResolution.fromRaw(prefs[Keys.DEFAULT_RESOLUTION]),
            autoSaveToGallery = prefs[Keys.AUTO_SAVE_GALLERY] ?: false
        )
    }

    suspend fun setPreferredLanguage(language: PromptLanguage) {
        appContext.vidCraftDataStore.edit { it[Keys.PREFERRED_LANGUAGE] = language.name }
    }

    suspend fun setDefaultDuration(duration: VideoDurationOption) {
        appContext.vidCraftDataStore.edit { it[Keys.DEFAULT_DURATION_SECONDS] = duration.seconds }
    }

    suspend fun setDefaultResolution(resolution: VideoResolution) {
        appContext.vidCraftDataStore.edit { it[Keys.DEFAULT_RESOLUTION] = resolution.name }
    }

    suspend fun setAutoSaveToGallery(enabled: Boolean) {
        appContext.vidCraftDataStore.edit { it[Keys.AUTO_SAVE_GALLERY] = enabled }
    }
}
