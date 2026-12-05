package com.artefgo.metro.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

data class Weather(
    val tempC: Double,
    val code: Int,
    val isDay: Boolean,
    val humidity: Int?,
    val windKmh: Double?
)

/** Clima con Open-Meteo (gratis, sin clave). */
object WeatherRepository {
    /** Intenta Open-Meteo y, si falla, wttr.in. Devuelve el clima o el error para mostrarlo. */
    suspend fun fetch(lat: Double, lon: Double): Result<Weather> = withContext(Dispatchers.IO) {
        val first = runCatching { openMeteo(lat, lon) }
        if (first.isSuccess) return@withContext first
        val second = runCatching { wttr(lat, lon) }
        if (second.isSuccess) second
        else Result.failure(Exception("Open-Meteo: ${first.exceptionOrNull()?.message} · wttr: ${second.exceptionOrNull()?.message}"))
    }

    private fun get(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 12_000
            readTimeout = 12_000
            setRequestProperty("User-Agent", "ArtefgoMetro/1.0 (Android launcher)")
            setRequestProperty("Accept", "application/json")
        }
        try {
            val code = conn.responseCode
            if (code != 200) error("HTTP $code")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun openMeteo(lat: Double, lon: Double): Weather {
        val text = get(
            String.format(
                Locale.US,
                "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f" +
                    "&current=temperature_2m,weather_code,is_day,relative_humidity_2m,wind_speed_10m&timezone=auto",
                lat, lon
            )
        )
        val c = JSONObject(text).getJSONObject("current")
        return Weather(
            tempC = c.getDouble("temperature_2m"),
            code = c.optInt("weather_code", 0),
            isDay = c.optInt("is_day", 1) == 1,
            humidity = if (c.has("relative_humidity_2m")) c.optInt("relative_humidity_2m") else null,
            windKmh = if (c.has("wind_speed_10m")) c.optDouble("wind_speed_10m") else null
        )
    }

    private fun wttr(lat: Double, lon: Double): Weather {
        val text = get(String.format(Locale.US, "https://wttr.in/%.4f,%.4f?format=j1", lat, lon))
        val cur = JSONObject(text).getJSONArray("current_condition").getJSONObject(0)
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        return Weather(
            tempC = cur.getString("temp_C").toDouble(),
            code = wwoToWmo(cur.optString("weatherCode", "113").toIntOrNull() ?: 113),
            isDay = hour in 7..18,
            humidity = cur.optString("humidity").toIntOrNull(),
            windKmh = cur.optString("windspeedKmph").toDoubleOrNull()
        )
    }

    /** Códigos de wttr.in (WWO) → códigos WMO que usa el resto de la app. */
    private fun wwoToWmo(c: Int): Int = when (c) {
        113 -> 0
        116 -> 2
        119, 122 -> 3
        143, 248, 260 -> 45
        176, 263, 266, 293, 296, 299, 302, 305, 308, 311, 314, 353, 356, 359 -> 61
        179, 227, 230, 317, 320, 323, 326, 329, 332, 335, 338, 350, 362, 365, 368, 371, 374, 377 -> 71
        200, 386, 389, 392, 395 -> 95
        else -> 2
    }

    fun describe(code: Int): String = when (code) {
        0 -> "Despejado"
        1 -> "Mayormente despejado"
        2 -> "Parcialmente nublado"
        3 -> "Nublado"
        45, 48 -> "Niebla"
        in 51..57 -> "Llovizna"
        in 61..67 -> "Lluvia"
        in 71..77 -> "Nieve"
        in 80..82 -> "Chubascos"
        85, 86 -> "Chubascos de nieve"
        in 95..99 -> "Tormenta"
        else -> "—"
    }

    fun isRain(code: Int) = code in 51..67 || code in 80..82 || code in 95..99

    fun cloudiness(code: Int): Float = when {
        code == 0 -> 0.1f
        code == 1 -> 0.3f
        code == 2 -> 0.55f
        code == 3 || code == 45 || code == 48 -> 0.85f
        isRain(code) || code in 71..86 -> 1f
        else -> 0.3f
    }
}
