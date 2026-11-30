package com.guna.nova

import android.content.Context
import android.media.AudioManager
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * Single speech output controller.
 *
 * Recognition is paused for the complete lifetime of the active utterance.
 * Utterance IDs prevent a cancelled QUEUE_FLUSH response from resuming the
 * microphone while a newer response is still speaking.
 */
object NovaSpeech {
    @Volatile private var engine: TextToSpeech? = null
    @Volatile private var ready = false
    @Volatile private var pending: String? = null
    @Volatile private var activeUtteranceId: String? = null
    private val utteranceSequence = AtomicLong(0L)
    private val localVoiceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Synchronized
    fun speak(context: Context, message: String) {
        val text = message.trim()
        if (text.isBlank()) return

        WakeWordService.publish(context, "Responding", text)
        if (KokoroVoicePackManager.state.value.ready) {
            WakeWordService.pauseForSpeech()
            localVoiceScope.launch {
                val played = try { KokoroVoicePackManager.speak(text) } catch (_: Exception) { false }
                if (played) {
                    WakeWordService.resumeAfterSpeech()
                } else {
                    WakeWordService.resumeAfterSpeech()
                    speakWithSystemVoice(context, text)
                }
            }
            return
        }

        speakWithSystemVoice(context, text)
    }

    @Synchronized
    private fun speakWithSystemVoice(context: Context, text: String) {
        WakeWordService.pauseForSpeech()
        val current = engine
        if (current == null) {
            pending = text
            engine = TextToSpeech(context.applicationContext) { status ->
                synchronized(this) {
                    val tts = engine ?: return@synchronized
                    if (status == TextToSpeech.SUCCESS) {
                        ready = true
                        WakeWordService.publish(context.applicationContext, "Responding", "Voice engine ready")
                        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) = Unit

                            override fun onDone(utteranceId: String?) {
                                finishUtterance(utteranceId)
                            }

                            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                                finishUtterance(utteranceId)
                            }

                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) {
                                finishUtterance(utteranceId)
                            }

                            override fun onError(utteranceId: String?, errorCode: Int) {
                                finishUtterance(utteranceId)
                            }
                        })

                        val queued = pending
                        pending = null
                        if (ready && !queued.isNullOrBlank()) speakReady(context.applicationContext, tts, queued)
                        else {
                            activeUtteranceId = null
                            WakeWordService.resumeAfterSpeech()
                        }
                    } else {
                        ready = false
                        WakeWordService.publish(context.applicationContext, "Error", "Android text-to-speech initialization failed")
                        pending = null
                        activeUtteranceId = null
                        WakeWordService.resumeAfterSpeech()
                    }
                }
            }
            return
        }

        if (!ready) {
            pending = text
            return
        }
        speakReady(context.applicationContext, current, text)
    }

    @Synchronized
    private fun speakReady(context: Context, tts: TextToSpeech, text: String) {
        VoicePackManager.applySelectedVoice(context, tts, text)
        val id = "nova-response-${utteranceSequence.incrementAndGet()}"
        activeUtteranceId = id
        tts.setSpeechRate(1.0f)
        val speechParams = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
        }
        val result = tts.speak(text, TextToSpeech.QUEUE_FLUSH, speechParams, id)
        if (result == TextToSpeech.ERROR) {
            WakeWordService.publish(context, "Error", "Android could not start speech output")
            activeUtteranceId = null
            WakeWordService.resumeAfterSpeech()
        }
    }

    @Synchronized
    private fun finishUtterance(utteranceId: String?) {
        if (utteranceId != null && activeUtteranceId == utteranceId) {
            activeUtteranceId = null
            WakeWordService.resumeAfterSpeech()
        }
    }

    @Synchronized
    fun stop() {
        activeUtteranceId = null
        pending = null
        engine?.stop()
        WakeWordService.resumeAfterSpeech()
    }

    @Synchronized
    fun shutdown() {
        activeUtteranceId = null
        pending = null
        engine?.stop()
        engine?.shutdown()
        engine = null
        ready = false
        WakeWordService.resumeAfterSpeech()
    }
}
