package com.livetranslate.pro.core.common.datastore

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.livetranslate.pro.core.common.model.AppSettings
import com.livetranslate.pro.core.common.model.DeviceProfile
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

private val Context.ltpDataStore: DataStore<Preferences> by preferencesDataStore(name = "livetranslate_pro_prefs")

@Singleton
class AppSettingsStore @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val keySettingsJson = stringPreferencesKey("app_settings_json")
    private val keyDeviceProfileJson = stringPreferencesKey("device_profile_json")

    val settingsFlow: Flow<AppSettings> = context.ltpDataStore.data
        .map { prefs ->
            val raw = prefs[keySettingsJson]
            if (raw.isNullOrBlank()) {
                AppSettings()
            } else {
                runCatching { json.decodeFromString<AppSettings>(raw) }.getOrDefault(AppSettings())
            }
        }
        .catch { emit(AppSettings()) }

    val deviceProfileFlow: Flow<DeviceProfile> = context.ltpDataStore.data
        .map { prefs ->
            val raw = prefs[keyDeviceProfileJson]
            if (raw.isNullOrBlank()) {
                DeviceProfile()
            } else {
                runCatching { json.decodeFromString<DeviceProfile>(raw) }.getOrDefault(DeviceProfile())
            }
        }
        .catch { emit(DeviceProfile()) }

    suspend fun updateSettings(transform: (AppSettings) -> AppSettings) {
        context.ltpDataStore.edit { prefs ->
            val current = prefs[keySettingsJson]?.let {
                runCatching { json.decodeFromString<AppSettings>(it) }.getOrNull()
            } ?: AppSettings()
            val updated = transform(current)
            prefs[keySettingsJson] = json.encodeToString(updated)
        }
    }

    suspend fun saveDeviceProfile(profile: DeviceProfile) {
        context.ltpDataStore.edit { prefs ->
            prefs[keyDeviceProfileJson] = json.encodeToString(profile)
        }
    }
}
