package com.example.meta

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

internal class SpokenReply(context: Context) {
    private val initialized = CompletableDeferred<Boolean>()
    private var pending: Pair<String, CompletableDeferred<Unit>>? = null
    private val engine = TextToSpeech(context) { status ->
        initialized.complete(status == TextToSpeech.SUCCESS)
    }

    init {
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String) = Unit
            override fun onDone(utteranceId: String) = finish(utteranceId)
            @Deprecated("Required by the Android TTS listener")
            override fun onError(utteranceId: String) = finish(utteranceId)
            override fun onError(utteranceId: String, errorCode: Int) = finish(utteranceId)
            override fun onStop(utteranceId: String, interrupted: Boolean) = finish(utteranceId)

            private fun finish(id: String) {
                synchronized(this@SpokenReply) {
                    pending?.takeIf { it.first == id }?.second?.complete(Unit)
                }
            }
        })
    }

    suspend fun say(text: String) {
        if (withTimeoutOrNull(2_000) { initialized.await() } != true) return
        engine.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        val id = UUID.randomUUID().toString()
        val completion = CompletableDeferred<Unit>()
        synchronized(this) { pending = id to completion }
        try {
            if (engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) == TextToSpeech.SUCCESS) {
                if (withTimeoutOrNull(8_000) { completion.await() } == null) engine.stop()
            }
        } finally {
            synchronized(this) { pending = null }
        }
    }

    fun stop() {
        engine.stop()
        synchronized(this) { pending?.second?.complete(Unit) }
    }
}
