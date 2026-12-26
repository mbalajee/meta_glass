package com.example.meta

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import androidx.annotation.RequiresPermission
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import java.io.IOException
import java.net.URL
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException
import org.json.JSONObject

internal class WeatherClient(private val context: Context) {
    fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    suspend fun getLocalWeather(): CurrentWeather {
        val position = phoneLocation()
        return fetchCurrentWeather(position.latitude, position.longitude, TemperatureUnit.forLocale(Locale.getDefault()))
    }

    private suspend fun phoneLocation(): Location {
        if (ContextCompat.checkSelfPermission(context, ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            throw WeatherUnavailable("Allow location access to get your local weather.")
        }
        val manager = context.getSystemService(LocationManager::class.java)
        if (manager == null || !manager.isLocationEnabled) {
            throw WeatherUnavailable("Turn on location on your phone to get the local weather.")
        }

        val providers = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
        }.filter { it in manager.allProviders && manager.isProviderEnabled(it) }

        try {
            // A short-lived cached fix also covers phones that take longer to produce a new one.
            val cached = providers.mapNotNull { manager.getLastKnownLocation(it) }
                .maxByOrNull { it.elapsedRealtimeNanos }
            val age = cached?.let { SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos }
            if (cached != null && age != null && age in 0..TimeUnit.SECONDS.toNanos(30)) return cached

            for (provider in providers) {
                withTimeoutOrNull(4_000) { currentFix(manager, provider) }?.let { return it }
            }
            if (cached != null && age != null && age in 0..TimeUnit.MINUTES.toNanos(5)) return cached
        } catch (_: SecurityException) {
            throw WeatherUnavailable("Allow location access to get your local weather.")
        } catch (_: IllegalArgumentException) {
            throw WeatherUnavailable("I couldn’t get your location. Try asking for the weather again.")
        }
        throw WeatherUnavailable("I couldn’t get your location. Try asking for the weather again.")
    }

    @RequiresPermission(ACCESS_COARSE_LOCATION)
    private suspend fun currentFix(manager: LocationManager, provider: String): Location? =
        suspendCancellableCoroutine { continuation ->
            val cancellation = CancellationSignal()
            continuation.invokeOnCancellation { cancellation.cancel() }
            LocationManagerCompat.getCurrentLocation(
                manager, provider, cancellation, context.mainExecutor,
            ) { location -> continuation.resume(location) }
        }
}

internal suspend fun fetchCurrentWeather(
    latitude: Double,
    longitude: Double,
    unit: TemperatureUnit,
): CurrentWeather = withContext(Dispatchers.IO) {
    // Keep the coordinates at roughly neighborhood precision for the weather request.
    val lat = String.format(Locale.US, "%.2f", latitude)
    val lon = String.format(Locale.US, "%.2f", longitude)
    val url = URL(
        "https://api.open-meteo.com/v1/forecast" +
            "?latitude=$lat&longitude=$lon" +
            "&current=temperature_2m,apparent_temperature,weather_code" +
            "&daily=temperature_2m_max,temperature_2m_min&forecast_days=1&timezone=auto" +
            "&temperature_unit=${unit.parameter}",
    )
    val request = url.openConnection() as HttpsURLConnection
    try {
        request.connectTimeout = 6_000
        request.readTimeout = 6_000
        request.instanceFollowRedirects = false
        if (request.responseCode != HttpsURLConnection.HTTP_OK) {
            throw WeatherUnavailable("The weather service couldn’t provide an update. Try again in a moment.")
        }

        val json = JSONObject(request.inputStream.bufferedReader().use { it.readText() })
        val current = json.getJSONObject("current")
        val temperature = current.getDouble("temperature_2m")
        if (!temperature.isFinite()) throw JSONException("Invalid temperature")
        val daily = json.optJSONObject("daily")
        CurrentWeather(
            temperature = temperature.roundToInt(),
            feelsLike = current.optDouble("apparent_temperature").roundedOrNull(),
            conditionCode = current.optInt("weather_code", -1),
            high = daily?.optJSONArray("temperature_2m_max")?.optDouble(0).roundedOrNull(),
            low = daily?.optJSONArray("temperature_2m_min")?.optDouble(0).roundedOrNull(),
            unit = unit,
        )
    } catch (_: IOException) {
        throw WeatherUnavailable("I couldn’t reach the weather service. Check your internet connection and try again.")
    } catch (_: JSONException) {
        throw WeatherUnavailable("The weather service couldn’t provide an update. Try again in a moment.")
    } finally {
        request.disconnect()
    }
}

internal class WeatherUnavailable(message: String) : Exception(message)

internal enum class TemperatureUnit(val parameter: String, val spoken: String) {
    FAHRENHEIT("fahrenheit", "Fahrenheit"),
    CELSIUS("celsius", "Celsius");

    companion object {
        fun forLocale(locale: Locale): TemperatureUnit =
            if (locale.country == "US") FAHRENHEIT else CELSIUS
    }
}

internal data class CurrentWeather(
    val temperature: Int,
    val feelsLike: Int?,
    val conditionCode: Int,
    val high: Int?,
    val low: Int?,
    val unit: TemperatureUnit,
) {
    fun spokenText(): String = buildString {
        append("Right now it’s $temperature degrees ${unit.spoken}")
        weatherCondition(conditionCode)?.let { append(" with $it") }
        append('.')
        if (feelsLike != null && feelsLike != temperature) append(" It feels like $feelsLike degrees.")
        if (high != null && low != null) append(" Today’s high is $high and the low is $low.")
    }
}

private fun Double?.roundedOrNull(): Int? = this?.takeIf { it.isFinite() }?.roundToInt()

private fun weatherCondition(code: Int): String? = when (code) {
    0 -> "clear skies"
    1 -> "mostly clear skies"
    2 -> "partly cloudy skies"
    3 -> "overcast skies"
    45, 48 -> "fog"
    51, 53, 55 -> "drizzle"
    56, 57 -> "freezing drizzle"
    61, 63, 65 -> "rain"
    66, 67 -> "freezing rain"
    71, 73, 75, 77 -> "snow"
    80, 81, 82 -> "rain showers"
    85, 86 -> "snow showers"
    95 -> "thunderstorms"
    96, 99 -> "thunderstorms with hail"
    else -> null
}
