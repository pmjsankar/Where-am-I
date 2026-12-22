package com.pmj.where

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.media.AudioAttributes
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.Granularity
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class TrackingState(
    val isTracking: Boolean = false,
    val location: String? = null
)

/**
 * Foreground service that tracks the user's location, reverse-geocodes it off the main thread,
 * exposes tracking state via [trackingState], and announces the locality using Text-to-Speech.
 */
class LocationService : Service() {

    private var serviceRunningInForeground = false
    private var isBound = false

    private val localBinder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var notificationManager: NotificationManager
    private lateinit var fusedLocationProviderClient: FusedLocationProviderClient
    private lateinit var locationRequest: LocationRequest
    private lateinit var locationCallback: LocationCallback

    private var geocodeJob: Job? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsDestroyed = false
    private var pendingSpeechText: String? = null

    private val _trackingState = MutableStateFlow(TrackingState())
    val trackingState: StateFlow<TrackingState> = _trackingState.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(NotificationManager::class.java)
        createNotificationChannel()
        initTextToSpeech()

        fusedLocationProviderClient = LocationServices.getFusedLocationProviderClient(this)

        locationRequest = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, UPDATE_INTERVAL_MS)
            .setMinUpdateIntervalMillis(FASTEST_UPDATE_INTERVAL_MS)
            .setMaxUpdateDelayMillis(MAX_UPDATE_DELAY_MS)
            .setGranularity(Granularity.GRANULARITY_PERMISSION_LEVEL)
            .setWaitForAccurateLocation(false)
            .build()

        locationCallback = object : LocationCallback() {
            override fun onLocationResult(locationResult: LocationResult) {
                val location = locationResult.lastLocation ?: return
                handleLocationUpdate(location)
            }
        }
    }

    private fun initTextToSpeech() {
        tts = TextToSpeech(applicationContext) { status ->
            if (ttsDestroyed) return@TextToSpeech
            if (status == TextToSpeech.SUCCESS) {
                val engine = tts ?: return@TextToSpeech
                val attrs = AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .build()
                engine.setAudioAttributes(attrs)

                val preferredLocale = Locale.Builder()
                    .setLanguage(TTS_LANGUAGE)
                    .setRegion(TTS_REGION)
                    .build()
                val result = engine.setLanguage(preferredLocale)
                if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                    Log.w(TAG, "Preferred TTS locale ($TTS_LANGUAGE-$TTS_REGION) unavailable; falling back to default.")
                    val fallbackResult = engine.setLanguage(Locale.getDefault())
                    if (fallbackResult == TextToSpeech.LANG_MISSING_DATA || fallbackResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                        Log.e(TAG, "Default TTS locale is also unavailable.")
                        return@TextToSpeech
                    }
                }

                ttsReady = true
                pendingSpeechText?.let { text ->
                    pendingSpeechText = null
                    speakLocation(text)
                }
            } else {
                Log.e(TAG, "TextToSpeech initialization failed with status $status")
            }
        }
    }

    private fun handleLocationUpdate(location: Location) {
        geocodeJob?.cancel()
        geocodeJob = serviceScope.launch {
            val locationStr = resolveAddressString(location)
            if (!_trackingState.value.isTracking || locationStr.isNullOrBlank()) {
                return@launch
            }

            Log.i(TAG, locationStr)
            _trackingState.update { it.copy(location = locationStr) }
            speakLocation(locationStr)

            if (serviceRunningInForeground) {
                notificationManager.notify(NOTIFICATION_ID, generateNotification(locationStr))
            }
        }
    }

    /**
     * Announces [text] immediately and queues staggered repeats separated by silence so longer
     * place names finish speaking without overlapping or cutting off.
     */
    private fun speakLocation(text: String) {
        val engine = tts
        if (engine == null || !ttsReady) {
            pendingSpeechText = text
            return
        }

        engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, newUtteranceId())
        repeat(TTS_REPEAT_COUNT - 1) {
            engine.playSilentUtterance(TTS_DELAY_MS, TextToSpeech.QUEUE_ADD, newUtteranceId())
            engine.speak(text, TextToSpeech.QUEUE_ADD, null, newUtteranceId())
        }
    }

    private fun newUtteranceId(): String = UUID.randomUUID().toString()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val cancelLocationTrackingFromNotification =
            intent?.getBooleanExtra(EXTRA_CANCEL_LOCATION_TRACKING_FROM_NOTIFICATION, false) == true

        if (cancelLocationTrackingFromNotification) {
            unsubscribeFromLocationUpdates(stopService = true)
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent): IBinder {
        isBound = true
        return localBinder
    }

    override fun onRebind(intent: Intent) {
        isBound = true
        super.onRebind(intent)
    }

    override fun onUnbind(intent: Intent): Boolean {
        isBound = false
        if (!_trackingState.value.isTracking) {
            stopSelf()
        }
        return true
    }

    override fun onDestroy() {
        ttsDestroyed = true
        ttsReady = false
        pendingSpeechText = null
        geocodeJob?.cancel()
        serviceScope.cancel()

        try {
            fusedLocationProviderClient.removeLocationUpdates(locationCallback)
        } catch (unlikely: SecurityException) {
            Log.e(TAG, "Lost location permissions while destroying service.", unlikely)
        }

        tts?.stop()
        tts?.shutdown()
        tts = null
        super.onDestroy()
    }

    fun subscribeToLocationUpdates(): Boolean {
        if (!hasLocationPermission(this)) {
            Log.w(TAG, "Cannot start location updates without location permission.")
            return false
        }
        if (_trackingState.value.isTracking) {
            return true
        }

        // Start as a foreground service immediately while the Activity is in the foreground to
        // satisfy Android 12+ background start restrictions and Android 14+ FGS type enforcement.
        val serviceIntent = Intent(applicationContext, LocationService::class.java)
        ContextCompat.startForegroundService(applicationContext, serviceIntent)

        if (!promoteToForeground()) {
            stopSelf()
            return false
        }

        return try {
            fusedLocationProviderClient.requestLocationUpdates(
                locationRequest,
                locationCallback,
                Looper.getMainLooper()
            )
            _trackingState.update { it.copy(isTracking = true) }
            true
        } catch (unlikely: SecurityException) {
            Log.e(TAG, "Lost location permissions. Couldn't request updates.", unlikely)
            demoteFromForeground()
            stopSelf()
            false
        }
    }

    fun unsubscribeFromLocationUpdates(stopService: Boolean = false) {
        geocodeJob?.cancel()
        pendingSpeechText = null
        tts?.stop()

        _trackingState.update { it.copy(isTracking = false) }

        try {
            fusedLocationProviderClient.removeLocationUpdates(locationCallback)
                .addOnCompleteListener { task ->
                    if (task.isSuccessful) {
                        Log.d(TAG, "Location callback removed.")
                    } else {
                        Log.d(TAG, "Failed to remove location callback.")
                    }
                }
        } catch (unlikely: SecurityException) {
            Log.e(TAG, "Lost location permissions. Couldn't remove updates.", unlikely)
        }

        demoteFromForeground()
        if (stopService || !isBound) {
            stopSelf()
        }
    }

    private fun promoteToForeground(): Boolean {
        val notification = generateNotification(_trackingState.value.location)
        val foregroundServiceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        } else {
            0
        }

        return try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, foregroundServiceType)
            serviceRunningInForeground = true
            true
        } catch (e: SecurityException) {
            Log.e(TAG, "Missing permission to start location foreground service.", e)
            false
        } catch (e: Exception) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is ForegroundServiceStartNotAllowedException
            ) {
                Log.e(TAG, "Foreground service start not allowed in current app state.", e)
                false
            } else {
                throw e
            }
        }
    }

    private fun demoteFromForeground() {
        if (serviceRunningInForeground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            serviceRunningInForeground = false
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.app_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun generateNotification(location: String?): Notification {
        val mainNotificationText = location ?: getString(R.string.no_location_text)
        val titleText = getString(R.string.app_name)

        val bigTextStyle = NotificationCompat.BigTextStyle()
            .bigText(mainNotificationText)
            .setBigContentTitle(titleText)

        val launchActivityIntent = Intent(this, MainActivity::class.java)
        val cancelIntent = Intent(this, LocationService::class.java).apply {
            putExtra(EXTRA_CANCEL_LOCATION_TRACKING_FROM_NOTIFICATION, true)
        }

        val pendingIntentFlags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

        val servicePendingIntent = PendingIntent.getService(
            this, REQUEST_CODE_STOP, cancelIntent, pendingIntentFlags
        )

        val activityPendingIntent = PendingIntent.getActivity(
            this, REQUEST_CODE_OPEN, launchActivityIntent, pendingIntentFlags
        )

        return NotificationCompat.Builder(applicationContext, NOTIFICATION_CHANNEL_ID)
            .setStyle(bigTextStyle)
            .setContentTitle(titleText)
            .setContentText(mainNotificationText)
            .setSmallIcon(R.drawable.ic_stat_location)
            .setContentIntent(activityPendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(
                R.drawable.ic_launch,
                getString(R.string.open),
                activityPendingIntent
            )
            .addAction(
                R.drawable.ic_cancel,
                getString(R.string.stop_location_updates_button_text),
                servicePendingIntent
            )
            .build()
    }

    /**
     * Reverse-geocodes [location] without blocking the main thread, using the async callback API
     * on Android 13+ and [Dispatchers.IO] on older versions.
     */
    private suspend fun resolveAddressString(location: Location): String? {
        if (!Geocoder.isPresent()) {
            Log.w(TAG, "Geocoder is not available on this device.")
            return null
        }

        val geocoder = Geocoder(this, Locale.getDefault())
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            suspendCancellableCoroutine { continuation ->
                try {
                    geocoder.getFromLocation(
                        location.latitude,
                        location.longitude,
                        1,
                        object : Geocoder.GeocodeListener {
                            override fun onGeocode(addresses: MutableList<Address>) {
                                if (continuation.isActive) {
                                    continuation.resume(selectBestLabel(addresses.firstOrNull()))
                                }
                            }

                            override fun onError(errorMessage: String?) {
                                Log.w(TAG, "Geocoder error: $errorMessage")
                                if (continuation.isActive) {
                                    continuation.resume(null)
                                }
                            }
                        }
                    )
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "Invalid coordinates for geocoding.", e)
                    if (continuation.isActive) {
                        continuation.resume(null)
                    }
                }
            }
        } else {
            withContext(Dispatchers.IO) {
                try {
                    @Suppress("DEPRECATION")
                    val addresses = geocoder.getFromLocation(location.latitude, location.longitude, 1)
                    selectBestLabel(addresses?.firstOrNull())
                } catch (e: IOException) {
                    Log.w(TAG, "Geocoder IO error.", e)
                    null
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "Invalid coordinates for geocoding.", e)
                    null
                }
            }
        }
    }

    private fun selectBestLabel(address: Address?): String? {
        if (address == null) return null
        return selectLocationLabel(
            locality = address.locality,
            subLocality = address.subLocality,
            subAdminArea = address.subAdminArea,
            adminArea = address.adminArea
        )
    }

    inner class LocalBinder : Binder() {
        internal val service: LocationService
            get() = this@LocationService
    }

    companion object {
        private const val TAG = "LocationService"
        private const val PACKAGE_NAME = "com.pmj.where"

        private const val EXTRA_CANCEL_LOCATION_TRACKING_FROM_NOTIFICATION =
            "$PACKAGE_NAME.extra.CANCEL_LOCATION_TRACKING_FROM_NOTIFICATION"

        private const val NOTIFICATION_ID = 12345678
        private const val REQUEST_CODE_OPEN = 0
        private const val REQUEST_CODE_STOP = 1
        private const val NOTIFICATION_CHANNEL_ID = "where_app_channel_01"

        private val UPDATE_INTERVAL_MS = TimeUnit.MINUTES.toMillis(10)
        private val FASTEST_UPDATE_INTERVAL_MS = TimeUnit.MINUTES.toMillis(10)
        private val MAX_UPDATE_DELAY_MS = TimeUnit.MINUTES.toMillis(15)

        private val TTS_DELAY_MS = TimeUnit.SECONDS.toMillis(4)
        private const val TTS_REPEAT_COUNT = 3
        private const val TTS_LANGUAGE = "ml"
        private const val TTS_REGION = "IN"

        fun hasLocationPermission(context: Context): Boolean {
            val fineGranted = ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            val coarseGranted = ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            return fineGranted || coarseGranted
        }

        internal fun selectLocationLabel(
            locality: String?,
            subLocality: String?,
            subAdminArea: String?,
            adminArea: String?
        ): String? {
            return sequenceOf(locality, subLocality, subAdminArea, adminArea)
                .mapNotNull { it?.trim() }
                .firstOrNull { it.isNotEmpty() }
        }
    }
}