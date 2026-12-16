package com.example.pogodakonspekt

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build

class WeatherApp : Application() {

    override fun onCreate() {
        super.onCreate()
        createWeatherNotificationChannel()
    }

    private fun createWeatherNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Zmiany pogody",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Powiadomienia o zauważalnej zmianie temperatury lub warunków pogodowych"
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    companion object {
        const val CHANNEL_ID = "weather_changes_channel"
    }
}