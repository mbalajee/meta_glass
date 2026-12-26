package com.example.meta

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.meta.ui.theme.MetaTheme
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.types.Permission
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val glasses get() = (application as GlassesApplication).glasses
    private var requestingPermission: Permission? = null
    private var requestingWeatherLocation = false

    private val bluetoothPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) glasses.connect(this)
        else glasses.report("Allow Nearby devices to connect to your glasses.")
    }

    private val wearablePermission = registerForActivityResult(Wearables.RequestPermissionContract()) { result ->
        requestingPermission?.let { glasses.permissionResult(it, result) }
        requestingPermission = null
    }

    private val weatherLocation = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        requestingWeatherLocation = false
        glasses.weatherLocationPermissionResult(granted)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestingPermission = savedInstanceState?.getString("wearablePermission")?.let { name ->
            listOf(Permission.CAMERA, Permission.MICROPHONE).firstOrNull { it.name == name }
        }
        requestingWeatherLocation = savedInstanceState?.getBoolean("weatherLocationPermission") == true
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                glasses.state.map { it.weatherPermissionPending }.distinctUntilChanged().collect { pending ->
                    if (pending && !requestingWeatherLocation) {
                        requestingWeatherLocation = true
                        weatherLocation.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
                    }
                }
            }
        }
        if (hasBluetoothPermission()) glasses.initialize()
        if (savedInstanceState == null) glasses.handleIntent(intent)
        enableEdgeToEdge()
        setContent {
            val status by glasses.state.collectAsState()
            val entries by glasses.timeline.collectAsState()
            val registrationRequested by glasses.externalRegistration.collectAsState()
            MetaTheme {
                ConversationScreen(
                    status = status,
                    entries = entries,
                    connect = ::connect,
                    updateGlasses = { glasses.openFirmwareUpdate(this) },
                    requestPermission = ::requestPermission,
                    listen = {
                        if (status.handsFree) glasses.command(VoiceCommand.STOP_LISTENING)
                        else glasses.setHandsFree(true)
                    },
                    command = glasses::command,
                    dismissError = glasses::clearError,
                )

                if (registrationRequested) {
                    AlertDialog(
                        onDismissRequest = { glasses.answerRegistration(this, false) },
                        title = { Text("Connect to Meta AI") },
                        text = {
                            Text(
                                "Allow Meta AI to connect this app to your paired glasses?",
                                Modifier.padding(top = 4.dp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = { glasses.answerRegistration(this, true) }) {
                                Text("Connect")
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { glasses.answerRegistration(this, false) }) {
                                Text("Cancel")
                            }
                        },
                    )
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (hasBluetoothPermission()) glasses.initialize()
        glasses.foreground(true)
    }

    override fun onStop() {
        glasses.foreground(false)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (hasBluetoothPermission()) glasses.initialize()
        glasses.handleIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("wearablePermission", requestingPermission?.name)
        outState.putBoolean("weatherLocationPermission", requestingWeatherLocation)
        super.onSaveInstanceState(outState)
    }

    private fun hasBluetoothPermission(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        ContextCompat.checkSelfPermission(
            this, Manifest.permission.BLUETOOTH_CONNECT,
        ) == PackageManager.PERMISSION_GRANTED

    private fun connect() {
        if (hasBluetoothPermission()) glasses.connect(this)
        else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            bluetoothPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
        }
    }

    private fun requestPermission(permission: Permission) {
        if (requestingPermission != null) return
        requestingPermission = permission
        try {
            wearablePermission.launch(permission)
        } catch (error: Exception) {
            requestingPermission = null
            glasses.report("Couldn’t open Meta AI to request access.", error)
        }
    }
}
