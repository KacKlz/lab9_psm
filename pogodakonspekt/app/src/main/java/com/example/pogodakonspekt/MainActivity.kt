package com.example.pogodakonspekt

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.launch

enum class PermissionState {
    NOT_ASKED,
    GRANTED,
    DENIED_ONCE,
    PERMANENTLY_DENIED
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                WeatherScreen()
            }
        }
    }
}

private fun evaluateLocationState(activity: Activity, repo: WeatherRepository): PermissionState {
    if (repo.hasAnyLocationPermission()) return PermissionState.GRANTED

    val showRationale =
        ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.ACCESS_FINE_LOCATION) ||
                ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.ACCESS_COARSE_LOCATION)

    val askedBefore =
        repo.hasAskedBefore(Manifest.permission.ACCESS_FINE_LOCATION) ||
                repo.hasAskedBefore(Manifest.permission.ACCESS_COARSE_LOCATION)

    return when {
        showRationale -> PermissionState.DENIED_ONCE
        askedBefore -> PermissionState.PERMANENTLY_DENIED
        else -> PermissionState.NOT_ASKED
    }
}

private fun evaluateNotificationState(activity: Activity, repo: WeatherRepository): PermissionState {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        return if (repo.areNotificationsEnabledInSystem()) PermissionState.GRANTED else PermissionState.PERMANENTLY_DENIED
    }
    if (repo.hasNotificationsPermission()) return PermissionState.GRANTED

    val showRationale = ActivityCompat.shouldShowRequestPermissionRationale(
        activity,
        Manifest.permission.POST_NOTIFICATIONS
    )
    val askedBefore = repo.hasAskedBefore(Manifest.permission.POST_NOTIFICATIONS)

    return when {
        showRationale -> PermissionState.DENIED_ONCE
        askedBefore -> PermissionState.PERMANENTLY_DENIED
        else -> PermissionState.NOT_ASKED
    }
}

private fun openAppSettings(context: android.content.Context) {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null)
    )
    context.startActivity(intent)
}

@Composable
fun WeatherScreen() {
    val context = LocalContext.current
    val activity = context as Activity
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val repo = remember { WeatherRepository(context) }
    val prefs = remember { context.getSharedPreferences("weather_prefs", android.content.Context.MODE_PRIVATE) }

    var locationPermState by remember { mutableStateOf(evaluateLocationState(activity, repo)) }
    var notifPermState by remember { mutableStateOf(evaluateNotificationState(activity, repo)) }
    var notificationsEnabled by remember {
        mutableStateOf(prefs.getBoolean("notif_enabled", false) && repo.areNotificationsEnabledInSystem())
    }

    var manualCity by remember { mutableStateOf(prefs.getString("manual_city", "") ?: "") }
    var statusMessage by remember { mutableStateOf("Wybierz lokalizację lub wpisz miasto ręcznie.") }
    var weatherResultText by remember { mutableStateOf<String?>(null) }

    var showLocationRationaleDialog by remember { mutableStateOf(false) }
    var showNotifRationaleDialog by remember { mutableStateOf(false) }

    fun refreshStates() {
        locationPermState = evaluateLocationState(activity, repo)
        notifPermState = evaluateNotificationState(activity, repo)
        if (!repo.areNotificationsEnabledInSystem() && notificationsEnabled) {
            notificationsEnabled = false
            prefs.edit().putBoolean("notif_enabled", false).apply()
            WeatherBackgroundWorker.cancelPeriodic(context)
        }
    }

    // Odświeżenie stanów po powrocie z Ustawień systemowych bez konieczności restartu aplikacji
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshStates()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    suspend fun loadWeatherFromCurrentLocation() {
        statusMessage = "Pobieranie położenia..."
        when (val loc = repo.fetchCurrentLocation()) {
            is LocationFetchResult.ServicesDisabled -> {
                statusMessage = "Usługi lokalizacji są wyłączone. Włącz je lub wpisz miasto ręcznie."
            }
            is LocationFetchResult.EmptyResult -> {
                statusMessage = "Nie udało się ustalić położenia (pusty odczyt). Wpisz miasto ręcznie."
            }
            is LocationFetchResult.Error -> {
                statusMessage = loc.message
            }
            is LocationFetchResult.Success -> {
                val label = if (loc.isApproximate) "Bieżące położenie (przybliżone)" else "Bieżące położenie"
                statusMessage = "Pobieranie pogody dla (${String.format("%.2f", loc.lat)}, ${String.format("%.2f", loc.lon)})..."
                repo.fetchWeatherByCoordinates(loc.lat, loc.lon, label)
                    .onSuccess { snap ->
                        weatherResultText = "${snap.locationLabel}: ${snap.temperatureC}°C, ${snap.conditionText}"
                        statusMessage = "Zaktualizowano pogodę."
                        repo.saveLastNotifiedSnapshot(snap)
                    }
                    .onFailure { err ->
                        statusMessage = "Błąd pobierania pogody: ${err.localizedMessage ?: "nieznany błąd"}"
                    }
            }
        }
    }

    // Kontrakty zarejestrowane na górze funkcji rysującej ekran
    val locationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        repo.markAsked(Manifest.permission.ACCESS_FINE_LOCATION)
        repo.markAsked(Manifest.permission.ACCESS_COARSE_LOCATION)
        refreshStates()
        if (repo.hasAnyLocationPermission()) {
            scope.launch { loadWeatherFromCurrentLocation() }
        } else {
            statusMessage = "Nie przyznano uprawnienia do lokalizacji. Możesz wpisać miasto ręcznie."
        }
    }

    val notificationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        repo.markAsked(Manifest.permission.POST_NOTIFICATIONS)
        refreshStates()
        if (granted && repo.areNotificationsEnabledInSystem()) {
            notificationsEnabled = true
            prefs.edit().putBoolean("notif_enabled", true).apply()
            WeatherBackgroundWorker.schedulePeriodic(context)
            statusMessage = "Włączono powiadomienia i cykliczne odświeżanie w tle."
        } else {
            notificationsEnabled = false
            prefs.edit().putBoolean("notif_enabled", false).apply()
            statusMessage = "Zgoda na powiadomienia nie została przyznana. Reszta aplikacji działa bez zmian."
        }
    }

    if (showLocationRationaleDialog) {
        AlertDialog(
            onDismissRequest = { showLocationRationaleDialog = false },
            title = { Text("Po co aplikacji lokalizacja?") },
            text = {
                Text(
                    "Lokalizacja (wystarczy przybliżona) pozwala pobrać pogodę dla Twojego bieżącego miejsca. " +
                            "Możesz też w każdej chwili wpisać miasto ręcznie."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showLocationRationaleDialog = false
                    locationLauncher.launch(
                        arrayOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION
                        )
                    )
                }) {
                    Text("Zapytaj ponownie")
                }
            },
            dismissButton = {
                TextButton(onClick = { showLocationRationaleDialog = false }) {
                    Text("Anuluj")
                }
            }
        )
    }

    if (showNotifRationaleDialog) {
        AlertDialog(
            onDismissRequest = { showNotifRationaleDialog = false },
            title = { Text("Po co powiadomienia?") },
            text = {
                Text(
                    "Powiadomienia informują o zauważalnej zmianie pogody, gdy aplikacja jest zamknięta. " +
                            "Ich brak nie blokuje sprawdzania pogody."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showNotifRationaleDialog = false
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }) {
                    Text("Zezwól")
                }
            },
            dismissButton = {
                TextButton(onClick = { showNotifRationaleDialog = false }) {
                    Text("Nie teraz")
                }
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Pogoda i uprawnienia", style = MaterialTheme.typography.headlineSmall)

        // Sekcja lokalizacji i 4 stanów uprawnienia
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Lokalizacja bieżąca", style = MaterialTheme.typography.titleMedium)
                Text("Stan uprawnienia: ${locationPermState.name}", style = MaterialTheme.typography.bodySmall)

                val locationButtonLabel = when (locationPermState) {
                    PermissionState.NOT_ASKED -> "Pobierz pogodę z lokalizacji"
                    PermissionState.GRANTED -> "Odśwież pogodę z lokalizacji"
                    PermissionState.DENIED_ONCE -> "Wyjaśnij i poproś o lokalizację"
                    PermissionState.PERMANENTLY_DENIED -> "Otwórz ustawienia lokalizacji"
                }

                Button(
                    onClick = {
                        refreshStates()
                        when (locationPermState) {
                            PermissionState.NOT_ASKED -> {
                                locationLauncher.launch(
                                    arrayOf(
                                        Manifest.permission.ACCESS_FINE_LOCATION,
                                        Manifest.permission.ACCESS_COARSE_LOCATION
                                    )
                                )
                            }
                            PermissionState.GRANTED -> {
                                scope.launch { loadWeatherFromCurrentLocation() }
                            }
                            PermissionState.DENIED_ONCE -> {
                                showLocationRationaleDialog = true
                            }
                            PermissionState.PERMANENTLY_DENIED -> {
                                openAppSettings(context)
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(locationButtonLabel)
                }
            }
        }

        // Sekcja ręcznego miasta (działa niezależnie od odmowy lokalizacji)
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Miasto wpisywane ręcznie", style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(
                    value = manualCity,
                    onValueChange = {
                        manualCity = it
                        prefs.edit().putString("manual_city", it).apply()
                    },
                    label = { Text("Nazwa miasta") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Button(
                    onClick = {
                        scope.launch {
                            statusMessage = "Pobieranie pogody dla miasta..."
                            repo.fetchWeatherByCity(manualCity)
                                .onSuccess { snap ->
                                    weatherResultText = "${snap.locationLabel}: ${snap.temperatureC}°C, ${snap.conditionText}"
                                    statusMessage = "Pobrano pogodę dla miasta."
                                    repo.saveLastNotifiedSnapshot(snap)
                                }
                                .onFailure { err ->
                                    statusMessage = err.localizedMessage ?: "Nie udało się pobrać pogody."
                                }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Sprawdź pogodę dla miasta")
                }
            }
        }

        // Wynik pogody i komunikaty
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Wynik", style = MaterialTheme.typography.titleMedium)
                Text(weatherResultText ?: "Brak pobranych danych pogodowych.")
                Text(statusMessage, style = MaterialTheme.typography.bodySmall)
            }
        }

        // Sekcja powiadomień i pracy w tle
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Powiadomienia o zmianie pogody", style = MaterialTheme.typography.titleMedium)
                        Text("Stan zgody: ${notifPermState.name}", style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(
                        checked = notificationsEnabled,
                        onCheckedChange = { enable ->
                            refreshStates()
                            if (!enable) {
                                notificationsEnabled = false
                                prefs.edit().putBoolean("notif_enabled", false).apply()
                                WeatherBackgroundWorker.cancelPeriodic(context)
                                statusMessage = "Wyłączono powiadomienia i pracę cykliczną."
                            } else {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !repo.hasNotificationsPermission()) {
                                    when (notifPermState) {
                                        PermissionState.DENIED_ONCE -> showNotifRationaleDialog = true
                                        PermissionState.PERMANENTLY_DENIED -> openAppSettings(context)
                                        else -> notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    }
                                } else {
                                    notificationsEnabled = true
                                    prefs.edit().putBoolean("notif_enabled", true).apply()
                                    WeatherBackgroundWorker.schedulePeriodic(context)
                                    statusMessage = "Włączono powiadomienia i pracę w tle."
                                }
                            }
                        }
                    )
                }

                if (notifPermState == PermissionState.PERMANENTLY_DENIED) {
                    OutlinedButton(
                        onClick = { openAppSettings(context) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Otwórz ustawienia powiadomień")
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            val sent = repo.showWeatherNotification(
                                title = "Próbne powiadomienie pogodowe",
                                message = "Dotknij, aby otworzyć aplikację."
                            )
                            statusMessage = if (sent) {
                                "Wysłano próbne powiadomienie."
                            } else {
                                "Nie wysłano: powiadomienia są wyłączone lub brak zgody."
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Test powiadomienia")
                    }

                    OutlinedButton(
                        onClick = {
                            WeatherBackgroundWorker.runOnceNow(context)
                            statusMessage = "Uruchomiono jednorazowe zadanie w tle."
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Test zadania w tle")
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
    }
}