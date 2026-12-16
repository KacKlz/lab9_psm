package com.example.pogodakonspekt

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

class WeatherBackgroundWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val repo = WeatherRepository(applicationContext)
        val prefs = applicationContext.getSharedPreferences("weather_prefs", Context.MODE_PRIVATE)
        val city = prefs.getString("manual_city", null)?.takeIf { it.isNotBlank() }

        val weatherResult = if (city != null) {
            repo.fetchWeatherByCity(city)
        } else {
            when (val loc = repo.fetchCurrentLocation()) {
                is LocationFetchResult.Success -> repo.fetchWeatherByCoordinates(
                    lat = loc.lat,
                    lon = loc.lon,
                    label = if (loc.isApproximate) "Okolica (przybliżone)" else "Bieżące położenie"
                )
                else -> {
                    Log.w("WeatherWorker", "Nie udalo sie pobrac polozenia w tle: $loc")
                    return Result.retry()
                }
            }
        }

        val snapshot = weatherResult.getOrElse {
            Log.w("WeatherWorker", "Blad pobierania pogody w tle", it)
            return Result.retry()
        }

        val previous = repo.getLastNotifiedSnapshot()
        if (repo.isSignificantChange(previous, snapshot)) {
            repo.showWeatherNotification(
                title = "Pogoda w: ${snapshot.locationLabel}",
                message = "${snapshot.temperatureC}°C – ${snapshot.conditionText}"
            )
        }
        repo.saveLastNotifiedSnapshot(snapshot)

        return Result.success()
    }

    companion object {
        const val UNIQUE_WORK_NAME = "periodic_weather_check"

        fun schedulePeriodic(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = PeriodicWorkRequestBuilder<WeatherBackgroundWorker>(
                15,
                TimeUnit.MINUTES
            )
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
        }

        fun cancelPeriodic(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK_NAME)
        }

        // Przydatne podczas rozwoju do szybkiego testu zadania bez czekania 15 minut
        fun runOnceNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<WeatherBackgroundWorker>().build()
            WorkManager.getInstance(context).enqueue(request)
        }
    }
}