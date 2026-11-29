package com.guna.nova

import android.content.Context
import android.content.Intent
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * Discovers voices supplied by the device's installed Android TTS engine.
 * Voice data installation is delegated to the selected system TTS provider;
 * Nova never downloads unverified third-party voice archives.
 */
object VoicePackManager {
    data class VoiceOption(
        val id: String,
        val label: String,
        val language: String,
        val country: String,
        val quality: Int,
        val requiresNetwork: Boolean
    )

    data class UiState(
        val status: String = "Checking Android voice packs…",
        val voices: List<VoiceOption> = emptyList(),
        val selectedId: String = "",
        val ready: Boolean = false
    )

    private val mutableState = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = mutableState.asStateFlow()
    @Volatile private var discoveryEngine: TextToSpeech? = null

    fun refresh(context: Context) {
        if (discoveryEngine != null) return
        mutableState.value = mutableState.value.copy(status = "Loading available Android voices…")
        discoveryEngine = TextToSpeech(context.applicationContext) { result ->
            val engine = discoveryEngine
            if (result != TextToSpeech.SUCCESS || engine == null) {
                mutableState.value = mutableState.value.copy(
                    status = "Android text-to-speech is unavailable. Install or enable a TTS engine in system settings.",
                    ready = false
                )
                return@TextToSpeech
            }
            val options = engine.voices.orEmpty().map { voice ->
                VoiceOption(
                    id = voice.name,
                    label = voice.name.substringAfterLast("-").replace('_', ' '),
                    language = voice.locale.displayLanguage,
                    country = voice.locale.displayCountry,
                    quality = voice.quality,
                    requiresNetwork = voice.isNetworkConnectionRequired
                )
            }.distinctBy { it.id }.sortedWith(
                compareBy<VoiceOption> { it.language }.thenBy { it.country }.thenBy { it.id }
            )
            val prefs = context.getSharedPreferences("nova_voice_packs", Context.MODE_PRIVATE)
            val saved = prefs.getString("selected_voice_id", "").orEmpty()
            val selected = options.firstOrNull { it.id == saved }?.id
                ?: options.firstOrNull { it.language.equals("English", true) && !it.requiresNetwork }?.id
                ?: options.firstOrNull()?.id.orEmpty()
            mutableState.value = UiState(
                status = if (options.isEmpty()) "No voice packs found. Check your Android TTS engine."
                    else "${options.size} Android voices available",
                voices = options,
                selectedId = selected,
                ready = options.isNotEmpty()
            )
            if (selected.isNotBlank() && selected != saved) {
                prefs.edit().putString("selected_voice_id", selected).apply()
            }
        }
    }

    fun select(context: Context, voiceId: String) {
        val option = mutableState.value.voices.firstOrNull { it.id == voiceId } ?: return
        context.getSharedPreferences("nova_voice_packs", Context.MODE_PRIVATE)
            .edit().putString("selected_voice_id", option.id).apply()
        mutableState.value = mutableState.value.copy(
            selectedId = option.id,
            status = "Selected ${option.language}${if (option.country.isBlank()) "" else " · ${option.country}"}"
        )
    }

    fun selectedVoiceId(context: Context): String =
        context.getSharedPreferences("nova_voice_packs", Context.MODE_PRIVATE)
            .getString("selected_voice_id", "").orEmpty()

    fun openSystemVoiceInstaller(context: Context) {
        val intent = Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (_: Exception) {
            try {
                context.startActivity(Intent("com.android.settings.TTS_SETTINGS")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {
                mutableState.value = mutableState.value.copy(
                    status = "Open Android Settings → Accessibility → Text-to-speech output to install voices."
                )
            }
        }
    }

    fun applySelectedVoice(context: Context, tts: TextToSpeech, text: String): Boolean {
        val voices = tts.voices.orEmpty()
        val selected = selectedVoiceId(context)
        val language = if (Regex("[\\u0B80-\\u0BFF]").containsMatchIn(text)) "ta" else "en"
        val selectedVoice = voices.firstOrNull { it.name == selected && it.locale.language == language }
            ?: voices.firstOrNull { it.name == selected }
        val fallback = voices.firstOrNull {
            it.locale.language == language && !it.isNetworkConnectionRequired
        } ?: voices.firstOrNull { it.locale.language == language }
        val voice = selectedVoice ?: fallback
        if (voice != null) {
            try {
                tts.voice = voice
                return true
            } catch (_: Exception) {
                // Fall through to the language default if a saved voice is no longer usable.
            }
        }
        val locale = if (language == "ta") Locale("ta", "IN") else Locale("en", "IN")
        val result = tts.setLanguage(locale)
        return result != TextToSpeech.LANG_MISSING_DATA &&
            result != TextToSpeech.LANG_NOT_SUPPORTED
    }

    fun release() {
        discoveryEngine?.shutdown()
        discoveryEngine = null
    }
}
