package com.example.meta

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class CurrentWeatherTest {
    @Test
    fun readsConditionsAndTodaysTemperatures() {
        val weather = CurrentWeather(41, 36, 61, 45, 33, TemperatureUnit.forLocale(Locale.US))

        assertEquals(
            "Right now it’s 41 degrees Fahrenheit with rain. It feels like 36 degrees. Today’s high is 45 and the low is 33.",
            weather.spokenText(),
        )
    }

    @Test
    fun canReadCurrentWeatherWhenOptionalDataIsUnavailable() {
        val weather = CurrentWeather(-1, -1, -1, null, null, TemperatureUnit.forLocale(Locale.CANADA))

        assertEquals("Right now it’s -1 degrees Celsius.", weather.spokenText())
    }
}
