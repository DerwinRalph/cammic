@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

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
import android.view.WindowManager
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
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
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
        Cam.init(this)
        enableEdgeToEdge()
        setContent {
            val context = LocalContext.current
            val colors = if (isSystemInDarkTheme()) dynamicDarkColorScheme(context)
            else dynamicLightColorScheme(context)
            MaterialTheme(colorScheme = colors) { App() }
        }
    }

    /** -1 returns to the system's own brightness. */
    fun setBrightness(value: Float) {
        window.attributes = window.attributes.apply { screenBrightness = value }
        val keepOn = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (value >= 0) window.addFlags(keepOn) else window.clearFlags(keepOn)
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
    val micOn by Mic.enabled.collectAsState()
    val camOn by Cam.enabled.collectAsState()
    var permissionDenied by remember { mutableStateOf(false) }
    var dimmed by remember { mutableStateOf(false) }
    var tab by rememberSaveable { mutableIntStateOf(0) }

    fun has(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) Cam.enabled.value = true
        else Cam.error.value = "Camera permission is needed. Allow it in the app's settings."
    }

    val permissions = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val granted = has(Manifest.permission.RECORD_AUDIO) || has(Manifest.permission.CAMERA)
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
            Text("CamMic", style = MaterialTheme.typography.headlineMedium)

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
                    }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (permissionDenied) {
                        Text(
                            "Microphone or camera permission is needed. Allow one in the app's settings.",
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    // What to send, next to Start/Stop so it can be changed from either tab.
                    OnOff("Use microphone", micOn) { Mic.setEnabled(it) }
                    OnOff("Use camera", camOn) { on ->
                        if (!on) Cam.enabled.value = false
                        else if (has(Manifest.permission.CAMERA)) Cam.enabled.value = true
                        else cameraPermission.launch(Manifest.permission.CAMERA)
                    }
                    if (running) {
                        FilledTonalButton(onClick = { MicService.stop(context) }, Modifier.fillMaxWidth()) {
                            Text("Stop")
                        }
                        TextButton(onClick = { dimmed = true }, Modifier.fillMaxWidth()) { Text("Dim the screen") }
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

            PrimaryTabRow(selectedTabIndex = tab) {
                for ((i, title) in listOf("Microphone", "Camera").withIndex())
                    Tab(selected = tab == i, onClick = { tab = i }, text = { Text(title) })
            }
            if (tab == 0) {
                if (!micOn) Text("The microphone is off. Switch it on above.")
                else {
                    if (running) LevelMeter()
                    MuteButton(muted)
                    SensitivityCard()
                    ProcessingCard()
                    MicrophoneCard()
                }
            } else {
                val cameraError by Cam.error.collectAsState()
                if (camOn && running) CameraCard()
                else if (camOn) Text("Press Start to see the camera.")
                else {
                    Text("The camera is off. Switch it on above.")
                    cameraError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            }
            TextButton(onClick = { Mic.forgetPcs() }) { Text("Forget paired PCs") }
        }
    }

    if (dimmed) DimOverlay { dimmed = false }

    pending?.let { request ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Pair with this PC?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("\"${request.name}\" (${request.ip}) wants to receive this phone's microphone and camera.")
                    Text(
                        "${request.code.take(3)} ${request.code.drop(3)}",
                        style = MaterialTheme.typography.displaySmall,
                    )
                    Text("Allow only if the PC shows the same code.")
                }
            },
            confirmButton = { TextButton(onClick = { request.answer(true) }) { Text("Codes match") } },
            dismissButton = { TextButton(onClick = { request.answer(false) }) { Text("Deny") } },
        )
    }
}

@Composable
private fun OnOff(label: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(value = on, role = Role.Switch, onValueChange = onChange)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        Switch(checked = on, onCheckedChange = null)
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
    val autoGain by Mic.autoGain.collectAsState()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            // a double tap on this line puts the sensitivity back to 0 dB
            Row(
                Modifier
                    .fillMaxWidth()
                    .pointerInput(Unit) { detectTapGestures(onDoubleTap = { if (!Mic.autoLevel.value) Mic.setGain(0f) }) }
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Sensitivity", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                // with Auto level on, the slider shows the gain it has chosen
                val shown = (if (auto) autoGain else gain).roundToInt()
                val db = if (shown > 0) "+$shown dB" else "$shown dB"
                Text(if (auto) "Auto  $db" else db)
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
                value = if (auto) autoGain.coerceIn(Mic.MIN_GAIN_DB, Mic.MAX_GAIN_DB) else gain,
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
            Row(
                Modifier
                    .fillMaxWidth()
                    .toggleable(
                        value = processing == Processing.CLEAN, role = Role.Switch,
                        onValueChange = { Mic.setProcessing(if (it) Processing.CLEAN else Processing.RAW) },
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Noise removal", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Switch(checked = processing == Processing.CLEAN, onCheckedChange = null)
            }
            Spacer(Modifier.height(4.dp))
            Text(processing.hint, style = MaterialTheme.typography.bodySmall)
            if (processing.callProcessing) {
                val callMode by Mic.callMode.collectAsState()
                Row(
                    Modifier
                        .fillMaxWidth()
                        .toggleable(value = callMode, role = Role.Switch, onValueChange = { Mic.setCallMode(it) })
                        .padding(top = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Act like a phone call")
                        Text(
                            "May be needed for One UI's Mic mode. Other apps' media gets much quieter while the mic is on.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(checked = callMode, onCheckedChange = null)
                }
            }
        }
    }
}
