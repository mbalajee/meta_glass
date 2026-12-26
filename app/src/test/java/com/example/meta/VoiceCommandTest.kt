package com.example.meta

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VoiceCommandTest {
    @Test
    fun matchesWholeUtterancesWithNormalSpeechPunctuation() {
        assertEquals(VoiceCommand.PHOTO, VoiceCommand.fromTranscript("Take a picture, add to app."))
        assertEquals(VoiceCommand.START_VIDEO, VoiceCommand.fromTranscript("START VIDEO!"))
        assertEquals(VoiceCommand.STOP_VIDEO, VoiceCommand.fromTranscript("Stop   recording."))
        assertEquals(VoiceCommand.STOP_LISTENING, VoiceCommand.fromTranscript("Stop listening!"))
        assertNull(VoiceCommand.fromTranscript("Don’t take a picture."))
        assertNull(VoiceCommand.fromTranscript("She said take a picture."))
    }

    @Test
    fun recognizesWeatherQuestionsWithOrWithoutAnApostrophe() {
        for (phrase in listOf("What’s the weather?", "Whats the weather?", "What is the weather like?")) {
            assertEquals(VoiceCommand.WEATHER, VoiceCommand.fromTranscript(phrase))
        }
        assertNull(VoiceCommand.fromTranscript("She asked what's the weather."))
    }

    @Test
    fun hevcParserHandlesConsecutiveStartCodesAndMixedPrefixLengths() {
        val stream = byteArrayOf(
            0, 0, 0, 1, 0, 0, 0, 1, 0x40, 1, 4,
            0, 0, 1, 0x42, 1, 8, 0, 0, 0, 1, 0x2a, 1, 2,
        )
        assertEquals(listOf(32, 33, 21), hevcUnits(stream).map { it.type })
    }
}
