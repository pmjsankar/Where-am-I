package com.pmj.where

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.snackbar.Snackbar
import com.pmj.where.databinding.ActivityMainBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private const val TAG = "MainActivity"

/**
 * Single-screen UI for starting and stopping [LocationService] and displaying the latest locality.
 * Uses only "while in use" location permissions paired with a location foreground service.
 */
class MainActivity : AppCompatActivity() {

    private var locationServiceBound = false
    private var locationService: LocationService? = null
    private var pendingStartTracking = false
    private var stateCollectionJob: Job? = null

    private lateinit var binding: ActivityMainBinding

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val locationGranted =
            results[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                results[Manifest.permission.ACCESS_COARSE_LOCATION] == true ||
                LocationService.hasLocationPermission(this)

        if (locationGranted) {
            startLocationUpdates()
        } else {
            Snackbar.make(
                binding.root,
                R.string.permission_denied_explanation,
                Snackbar.LENGTH_LONG
            )
                .setAction(R.string.settings) {
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", packageName, null)
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                    startActivity(intent)
                }
                .show()
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            val binder = service as LocationService.LocalBinder
            val boundService = binder.service
            locationService = boundService
            locationServiceBound = true
            observeServiceState(boundService)

            if (pendingStartTracking) {
                pendingStartTracking = false
                boundService.subscribeToLocationUpdates()
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            stateCollectionJob?.cancel()
            stateCollectionJob = null
            locationService = null
            locationServiceBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemBarInsets()

        binding.foregroundOnlyLocationButton.setOnClickListener {
            if (locationService?.trackingState?.value?.isTracking == true) {
                locationService?.unsubscribeFromLocationUpdates()
            } else if (LocationService.hasLocationPermission(this)) {
                startLocationUpdates()
            } else {
                requestForegroundPermissions()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val serviceIntent = Intent(this, LocationService::class.java)
        bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        stateCollectionJob?.cancel()
        stateCollectionJob = null
        if (locationServiceBound) {
            unbindService(serviceConnection)
            locationServiceBound = false
            locationService = null
        }
        super.onStop()
    }

    private fun applySystemBarInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.updatePadding(
                left = insets.left,
                top = insets.top,
                right = insets.right,
                bottom = insets.bottom
            )
            windowInsets
        }
    }

    private fun observeServiceState(service: LocationService) {
        stateCollectionJob?.cancel()
        stateCollectionJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                service.trackingState.collect { state ->
                    updateUi(state)
                }
            }
        }
    }

    private fun updateUi(state: TrackingState) {
        binding.foregroundOnlyLocationButton.setText(
            if (state.isTracking) {
                R.string.stop_receiving_location_updates_button_text
            } else {
                R.string.start_location_updates_button_text
            }
        )
        binding.outputTextView.text = state.location ?: getString(R.string.no_location_text)
    }

    private fun startLocationUpdates() {
        val service = locationService
        if (service != null) {
            val started = service.subscribeToLocationUpdates()
            if (!started) {
                Log.w(TAG, "Unable to start location updates.")
            }
        } else {
            Log.d(TAG, "Service not bound yet; deferring start request.")
            pendingStartTracking = true
        }
    }

    private fun requestForegroundPermissions() {
        val permissions = buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()

        val shouldShowRationale =
            shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION) ||
                shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_COARSE_LOCATION)

        if (shouldShowRationale) {
            Snackbar.make(
                binding.root,
                R.string.permission_rationale,
                Snackbar.LENGTH_LONG
            )
                .setAction(R.string.ok) {
                    permissionsLauncher.launch(permissions)
                }
                .show()
        } else {
            permissionsLauncher.launch(permissions)
        }
    }
}