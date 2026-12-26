package com.swissdark.launcher.data

import androidx.compose.runtime.Immutable
import com.swissdark.launcher.domain.Cities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/** The weather right now, e.g. 27 and "Partly cloudy". */
@Immutable
data class WeatherNow(val tempC: Int, val text: String)

/** open-meteo's answer in a word or two. */
object WeatherParse {
    fun parse(json: String): WeatherNow? {
        return try {
            val cur = Json.parseToJsonElement(json).jsonObject["current"]?.jsonObject ?: return null
            val t = cur["temperature_2m"]?.jsonPrimitive?.double ?: return null
            val code = cur["weather_code"]?.jsonPrimitive?.int ?: return null
            text(code).takeIf { it.isNotEmpty() }?.let { WeatherNow(t.roundToInt(), it) }
        } catch (_: Exception) {
            null
        }
    }

    /** WMO 4677 codes. Empty for the ones without a name here. */
    fun text(code: Int): String = when (code) {
        0 -> "Clear"
        1 -> "Mostly clear"
        2 -> "Partly cloudy"
        3 -> "Cloudy"
        45, 48 -> "Fog"
        in 51..57 -> "Drizzle"
        in 61..67 -> "Rain"
        in 71..77 -> "Snow"
        in 80..82 -> "Showers"
        85, 86 -> "Snow"
        in 95..99 -> "Storm"
        else -> ""
    }
}

/**
 * Weather for Home from open-meteo, which needs no key: fetched at start and every half hour. The
 * last answer is kept on disk and shown, for up to six hours, until a fresh one lands. Failures
 * are silent.
 */
class WeatherStore(
    private val scope: CoroutineScope,
    private val http: OkHttpClient,
    private val cache: File,
    private val city: () -> Cities.City,
) {
    private val _now = MutableStateFlow<WeatherNow?>(null)
    val now: StateFlow<WeatherNow?> = _now
    private val started = AtomicBoolean(false)

    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            cached()?.let { _now.value = it }
            while (isActive) {
                fetchAndStore()
                delay(30 * 60_000L)
            }
        }
    }

    /** For when the city changes. */
    fun refreshNow() {
        scope.launch { fetchAndStore() }
    }

    private suspend fun fetchAndStore() {
        val c = city()
        val url = "https://api.open-meteo.com/v1/forecast" +
            "?latitude=${c.latitude}&longitude=${c.longitude}&current=temperature_2m,weather_code&timezone=auto"
        try {
            val (code, body) = http.fetch(Request.Builder().url(url).build())
            if (code !in 200..299) return
            _now.value = WeatherParse.parse(body) ?: return
            cache.writeText("${System.currentTimeMillis()}|$body")
        } catch (_: IOException) {
            // Offline, or the disk is full: the next round tries again.
        }
    }

    private fun cached(): WeatherNow? = try {
        val (at, body) = cache.readText().split('|', limit = 2)
        if (System.currentTimeMillis() - at.toLong() > MAX_AGE_MS) null else WeatherParse.parse(body)
    } catch (_: Exception) {
        null // missing or damaged
    }

    private companion object {
        const val MAX_AGE_MS = 6 * 3_600_000L
    }
}
