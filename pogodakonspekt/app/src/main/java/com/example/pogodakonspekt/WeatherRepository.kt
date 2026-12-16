package com.example.pogodakonspekt

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.os.CancellationSignal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.coroutines.resume
import kotlin.math.abs

data class WeatherSnapshot(
    val locationLabel: String,
    val temperatureC: Double,
    val conditionText: String
)

sealed class LocationFetchResult {
    data class Success(val lat: Double, val lon: Double, val isApproximate: Boolean) : LocationFetchResult()
    data object ServicesDisabled : LocationFetchResult()
    data object EmptyResult : LocationFetchResult()
    data class Error(val message: String) : LocationFetchResult()
}

class WeatherRepository(private val context: Context) {

    private val prefs = context.getSharedPreferences("weather_prefs", Context.MODE_PRIVATE)

    fun hasAskedBefore(permission: String): Boolean =
        prefs.getBoolean("asked_$permission", false)

    fun markAsked(permission: String) {
        prefs.edit().putBoolean("asked_$permission", true).apply()
    }

    fun getLastNotifiedSnapshot(): WeatherSnapshot? {
        if (!prefs.contains("last_temp")) return null
        return WeatherSnapshot(
            locationLabel = prefs.getString("last_loc", "") ?: "",
            temperatureC = prefs.getFloat("last_temp", 0f).toDouble(),
            conditionText = prefs.getString("last_cond", "") ?: ""
        )
    }

    fun saveLastNotifiedSnapshot(snapshot: WeatherSnapshot) {
        prefs.edit()
            .putString("last_loc", snapshot.locationLabel)
            .putFloat("last_temp", snapshot.temperatureC.toFloat())
            .putString("last_cond", snapshot.conditionText)
            .apply()
    }

    fun isLocationEnabled(): Boolean {
        val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return LocationManagerCompat.isLocationEnabled(locationManager)
    }

    fun hasFineLocation(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED

    fun hasCoarseLocation(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED

    fun hasAnyLocationPermission(): Boolean = hasFineLocation() || hasCoarseLocation()

    fun hasNotificationsPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
    }

    fun areNotificationsEnabledInSystem(): Boolean {
        if (!hasNotificationsPermission()) return false
        val compatEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
        if (!compatEnabled) return false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = manager.getNotificationChannel(WeatherApp.CHANNEL_ID)
            if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) {
                return false
            }
        }
        return true
    }

    @SuppressLint("MissingPermission")
    suspend fun fetchCurrentLocation(): LocationFetchResult = withContext(Dispatchers.Main) {
        if (!hasAnyLocationPermission()) {
            return@withContext LocationFetchResult.Error("Brak uprawnienia do lokalizacji.")
        }
        if (!isLocationEnabled()) {
            return@withContext LocationFetchResult.ServicesDisabled
        }

        val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val isApproximateOnly = !hasFineLocation() && hasCoarseLocation()

        val location = suspendCancellableCoroutine { cont ->
            val signal = CancellationSignal()
            cont.invokeOnCancellation { signal.cancel() }

            LocationManagerCompat.getCurrentLocation(
                locationManager,
                LocationManager.FUSED_PROVIDER.takeIf {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                            locationManager.allProviders.contains(LocationManager.FUSED_PROVIDER)
                } ?: if (hasFineLocation() && locationManager.allProviders.contains(LocationManager.GPS_PROVIDER)) {
                    LocationManager.GPS_PROVIDER
                } else {
                    LocationManager.NETWORK_PROVIDER
                },
                signal,
                ContextCompat.getMainExecutor(context)
            ) { loc ->
                if (cont.isActive) cont.resume(loc)
            }
        }

        if (location == null) {
            Log.d("WeatherLoc", "getCurrentLocation zwrocilo null")
            LocationFetchResult.EmptyResult
        } else {
            Log.d("WeatherLoc", "Wspolrzedne: lat=${location.latitude}, lon=${location.longitude}, approx=$isApproximateOnly")
            LocationFetchResult.Success(
                lat = location.latitude,
                lon = location.longitude,
                isApproximate = isApproximateOnly
            )
        }
    }

    suspend fun fetchWeatherByCoordinates(lat: Double, lon: Double, label: String): Result<WeatherSnapshot> =
        withContext(Dispatchers.IO) {
            runCatching {
                val urlStr =
                    "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current=temperature_2m,weather_code"
                val jsonText = httpGet(urlStr)
                parseOpenMeteoCurrent(jsonText, label)
            }
        }

    suspend fun fetchWeatherByCity(city: String): Result<WeatherSnapshot> =
        withContext(Dispatchers.IO) {
            runCatching {
                val trimmed = city.trim()
                require(trimmed.isNotEmpty()) { "Podaj nazwę miasta." }

                val encoded = URLEncoder.encode(trimmed, "UTF-8")
                val geoUrl = "https://geocoding-api.open-meteo.com/v1/search?name=$encoded&count=1&language=pl"
                val geoJson = JSONObject(httpGet(geoUrl))
                val results = geoJson.optJSONArray("results")
                require(results != null && results.length() > 0) { "Nie znaleziono miasta: $trimmed" }

                val first = results.getJSONObject(0)
                val lat = first.getDouble("latitude")
                val lon = first.getDouble("longitude")
                val foundName = first.optString("name", trimmed)

                val weatherUrl =
                    "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current=temperature_2m,weather_code"
                parseOpenMeteoCurrent(httpGet(weatherUrl), foundName)
            }
        }

    private fun parseOpenMeteoCurrent(jsonText: String, label: String): WeatherSnapshot {
        val root = JSONObject(jsonText)
        val current = root.getJSONObject("current")
        val temp = current.getDouble("temperature_2m")
        val code = current.getInt("weather_code")
        return WeatherSnapshot(
            locationLabel = label,
            temperatureC = temp,
            conditionText = weatherCodeToPolish(code)
        )
    }

    private fun httpGet(urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 8000
            requestMethod = "GET"
        }
        return conn.inputStream.bufferedReader().use { it.readText() }
    }

    private fun weatherCodeToPolish(code: Int): String = when (code) {
        0 -> "Bezchmurnie"
        1, 2 -> "Częściowe zachmurzenie"
        3 -> "Pochmurno"
        45, 48 -> "Mgła"
        51, 53, 55, 61, 63, 65 -> "Deszcz"
        71, 73, 75 -> "Śnieg"
        95, 96, 99 -> "Burza"
        else -> "Zmienna pogoda (kod $code)"
    }

    fun isSignificantChange(old: WeatherSnapshot?, new: WeatherSnapshot): Boolean {
        if (old == null) return false
        val tempDiff = abs(old.temperatureC - new.temperatureC)
        val conditionChanged = old.conditionText != new.conditionText
        return tempDiff >= 1.5 || conditionChanged
    }

    @SuppressLint("MissingPermission")
    fun showWeatherNotification(title: String, message: String): Boolean {
        if (!areNotificationsEnabledInSystem()) {
            Log.d("WeatherNotif", "Powiadomienia wylaczone lub brak zgody")
            return false
        }

        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(context, WeatherApp.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(message)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)

        NotificationManagerCompat.from(context).notify(1001, builder.build())
        return true
    }
}