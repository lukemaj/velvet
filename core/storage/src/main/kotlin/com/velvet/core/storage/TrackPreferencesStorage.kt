package com.velvet.core.storage

import android.content.Context
import android.content.SharedPreferences
import com.velvet.core.model.tracks.TrackPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Persists the viewer's audio/subtitle language rules ([TrackPreferences]) in app-private
 * [SharedPreferences]. Holds only BCP 47 language codes; never personal or account data.
 */
class TrackPreferencesStorage(
    private val prefs: SharedPreferences,
) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
    )

    private val _preferences = MutableStateFlow(read())
    val preferences: StateFlow<TrackPreferences> = _preferences.asStateFlow()

    @Synchronized
    fun update(transform: (TrackPreferences) -> TrackPreferences): TrackPreferences {
        val next = sanitize(transform(_preferences.value))
        val encoded = json.encodeToString(StoredTrackPreferences.serializer(), StoredTrackPreferences.from(next))
        prefs.edit().putString(KEY_PREFERENCES, encoded).apply()
        _preferences.value = next
        return next
    }

    private fun read(): TrackPreferences {
        val raw = prefs.getString(KEY_PREFERENCES, null) ?: return TrackPreferences()
        val parsed = runCatching { json.decodeFromString(StoredTrackPreferences.serializer(), raw) }.getOrNull()
            ?: return TrackPreferences()
        return sanitize(parsed.toModel())
    }

    companion object {
        const val PREFS_NAME = "velvet_track_preferences"
        private const val KEY_PREFERENCES = "track_preferences_v1"
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        internal fun sanitize(prefs: TrackPreferences): TrackPreferences {
            val audio = prefs.audioLanguages.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                .ifEmpty { TrackPreferences().audioLanguages }
            val spoken = prefs.spokenLanguages?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct()
            val subtitle = prefs.subtitleLanguage.trim().ifEmpty { TrackPreferences().subtitleLanguage }
            val overrides = prefs.subtitleLanguageByAudio.entries
                .mapNotNull { (a, s) ->
                    val audioCode = a.trim()
                    val subCode = s.trim()
                    if (audioCode.isNotEmpty() && subCode.isNotEmpty()) audioCode to subCode else null
                }
                .toMap()
            return TrackPreferences(
                audioLanguages = audio,
                spokenLanguages = spoken,
                subtitleLanguage = subtitle,
                subtitleLanguageByAudio = overrides,
            )
        }
    }
}

@Serializable
private data class StoredTrackPreferences(
    val audioLanguages: List<String> = listOf("en", "pl"),
    val spokenLanguages: List<String>? = null,
    val subtitleLanguage: String = "en",
    val subtitleLanguageByAudio: Map<String, String> = emptyMap(),
) {
    fun toModel(): TrackPreferences = TrackPreferences(
        audioLanguages = audioLanguages,
        spokenLanguages = spokenLanguages,
        subtitleLanguage = subtitleLanguage,
        subtitleLanguageByAudio = subtitleLanguageByAudio,
    )

    companion object {
        fun from(model: TrackPreferences) = StoredTrackPreferences(
            audioLanguages = model.audioLanguages,
            spokenLanguages = model.spokenLanguages,
            subtitleLanguage = model.subtitleLanguage,
            subtitleLanguageByAudio = model.subtitleLanguageByAudio,
        )
    }
}
