@file:OptIn(ExperimentalMaterial3Api::class)

package com.networkmic.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.net.Inet4Address
import kotlin.math.log10
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Mic.init(this)
        enableEdgeToEdge()
        setContent {
            val context = LocalContext.current
            val colors = if (isSystemInDarkTheme()) dynamicDarkColorScheme(context)
            else dynamicLightColorScheme(context)
            MaterialTheme(colorScheme = colors) { App() }
        }
    }
}

private fun wifiAddress(context: Context): String? {
    val cm = context.getSystemService(ConnectivityManager::class.java)
    return cm.getLinkProperties(cm.activeNetwork)?.linkAddresses
        ?.firstOrNull { it.address is Inet4Address }?.address?.hostAddress
}

@Composable
private fun App() {
    val context = LocalContext.current
    val running by Mic.running.collectAsState()
    val muted by Mic.muted.collectAsState()
    val pc by Mic.connectedPc.collectAsState()
    val pending by Mic.pending.collectAsState()
    val error by Mic.error.collectAsState()
    var permissionDenied by remember { mutableStateOf(false) }

    val permissions = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val granted = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        permissionDenied = !granted
        if (granted) MicService.start(context)
    }

    Scaffold { inner ->
        Column(
            Modifier
                .padding(inner)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("Network Mic", style = MaterialTheme.typography.headlineMedium)

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        when {
                            !running -> "Off"
                            pc == null -> "Waiting for the PC app…"
                            muted -> "Connected to $pc — muted"
                            else -> "Live — streaming to $pc"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (running) {
                        Text(
                            "This phone: ${wifiAddress(context) ?: "not on Wi-Fi"}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        LevelMeter()
                    }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (permissionDenied) {
                        Text(
                            "Microphone permission is needed. Allow it in the app's settings.",
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (running) {
                        FilledTonalButton(onClick = { MicService.stop(context) }, Modifier.fillMaxWidth()) {
                            Text("Stop")
                        }
                    } else {
                        Button(
                            onClick = {
                                val wanted = mutableListOf(
                                    Manifest.permission.RECORD_AUDIO,
                                    Manifest.permission.POST_NOTIFICATIONS,
                                )
                                // Android 17 asks before an app may talk to devices on the Wi-Fi.
                                if (Build.VERSION.SDK_INT >= 37) wanted += "android.permission.ACCESS_LOCAL_NETWORK"
                                permissions.launch(wanted.toTypedArray())
                            },
                            Modifier.fillMaxWidth(),
                        ) { Text("Start") }
                    }
                }
            }

            MuteButton(muted)
            SensitivityCard()
            MicrophoneCard()
            ProcessingCard()
            TextButton(onClick = { Mic.forgetPcs() }) { Text("Forget approved PCs") }
        }
    }

    pending?.let { request ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Allow this PC?") },
            text = { Text("\"${request.name}\" (${request.ip}) wants to receive this phone's microphone.") },
            confirmButton = { TextButton(onClick = { Mic.allow(request) }) { Text("Allow") } },
            dismissButton = { TextButton(onClick = { Mic.deny(request) }) { Text("Deny") } },
        )
    }
}

@Composable
private fun LevelMeter() {
    val level by Mic.level.collectAsState()
    val db = if (level > 0.0001f) 20 * log10(level) else -80f
    LinearProgressIndicator(
        progress = { ((db + 60f) / 60f).coerceIn(0f, 1f) },
        modifier = Modifier
            .fillMaxWidth()
            .height(10.dp),
        color = if (level > 0.9f) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        drawStopIndicator = {},
    )
}

@Composable
private fun MuteButton(muted: Boolean) {
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(
            onClick = { Mic.muted.value = !muted },
            shape = CircleShape,
            color = if (muted) scheme.errorContainer else scheme.primaryContainer,
            modifier = Modifier.size(148.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    painterResource(if (muted) R.drawable.ic_mic_off else R.drawable.ic_mic),
                    contentDescription = if (muted) "Unmute" else "Mute",
                    tint = if (muted) scheme.onErrorContainer else scheme.onPrimaryContainer,
                    modifier = Modifier.size(64.dp),
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(if (muted) "Muted — tap to unmute" else "Tap to mute")
    }
}

@Composable
private fun SensitivityCard() {
    val gain by Mic.gainDb.collectAsState()
    val auto by Mic.autoLevel.collectAsState()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Sensitivity", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                val shown = gain.roundToInt()
                Text(if (auto) "Auto" else if (shown > 0) "+$shown dB" else "$shown dB")
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .toggleable(value = auto, role = Role.Switch, onValueChange = { Mic.setAutoLevel(it) })
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Auto level", modifier = Modifier.weight(1f))
                Switch(checked = auto, onCheckedChange = null)
            }
            Slider(
                value = gain,
                onValueChange = { Mic.setGain(it.roundToInt().toFloat()) },
                valueRange = Mic.MIN_GAIN_DB..Mic.MAX_GAIN_DB,
                enabled = !auto,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((label, db) in listOf("Low" to -10f, "Normal" to 0f, "High" to 10f, "Boost" to 20f)) {
                    FilterChip(
                        selected = !auto && gain == db,
                        enabled = !auto,
                        onClick = { Mic.setGain(db) },
                        label = { Text(label) },
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                if (auto) "The app keeps your voice at a steady volume, whether you are close to the phone or far from it."
                else "Raise it if you sound quiet on the PC. If the meter keeps turning red, lower it.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun MicrophoneCard() {
    val context = LocalContext.current
    val selected by Mic.micKey.collectAsState()
    var options by remember { mutableStateOf(Mic.mics(context)) }

    DisposableEffect(Unit) {
        val audioManager = context.getSystemService(AudioManager::class.java)
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) {
                options = Mic.mics(context)
            }

            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) {
                options = Mic.mics(context)
            }
        }
        audioManager.registerAudioDeviceCallback(callback, null)
        onDispose { audioManager.unregisterAudioDeviceCallback(callback) }
    }
    // A headset that was selected and then unplugged falls back to automatic.
    LaunchedEffect(options, selected) {
        if (selected != Mic.AUTO && options.none { it.key == selected }) Mic.setMic(Mic.AUTO)
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(vertical = 16.dp)) {
            Text(
                "Microphone",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            for (option in listOf(MicOption(Mic.AUTO, "Auto — let the phone choose")) + options) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .selectable(
                            selected = selected == option.key,
                            role = Role.RadioButton,
                            onClick = { Mic.setMic(option.key) },
                        )
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = selected == option.key, onClick = null)
                    Spacer(Modifier.width(12.dp))
                    Text(option.label)
                }
            }
        }
    }
}

@Composable
private fun ProcessingCard() {
    val processing by Mic.processing.collectAsState()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text("Sound processing", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (p in Processing.entries) {
                    FilterChip(
                        selected = processing == p,
                        onClick = { Mic.setProcessing(p) },
                        label = { Text(p.label) },
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(processing.hint, style = MaterialTheme.typography.bodySmall)
        }
    }
}
