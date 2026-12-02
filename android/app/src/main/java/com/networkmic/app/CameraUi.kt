@file:OptIn(ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.networkmic.app

import android.content.Context
import android.content.res.Configuration
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.material3.Tab
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.exp
import kotlin.math.ln

@Composable
fun CameraCard() {
    val mode by Cam.mode.collectAsState()
    val stats by Cam.stats.collectAsState()
    val hot by Cam.hot.collectAsState()
    val error by Cam.error.collectAsState()
    val spec = Cam.spec(mode.front)
    var tab by rememberSaveable { mutableIntStateOf(0) }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Preview(mode)
            Text(stats.ifEmpty { "Starting…" }, style = MaterialTheme.typography.bodySmall)
            Text("Tap the preview to focus. Double-tap a setting's name to reset it.", style = MaterialTheme.typography.bodySmall)
            if (hot) Text("The phone is hot, so quality is reduced until it cools.", color = MaterialTheme.colorScheme.error)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            // the same three groups as on the PC
            val groups = listOf("Video", "Manual", "More")
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                for ((i, title) in groups.withIndex())
                    SegmentedButton(
                        selected = tab == i,
                        onClick = { tab = i },
                        shape = SegmentedButtonDefaults.itemShape(i, groups.size),
                        icon = {},
                    ) { Text(title) }
            }
            when (tab) {
                0 -> VideoControls(spec, mode)
                1 -> ManualControls(spec, mode)
                else -> MoreControls(spec)
            }
        }
    }
}

@Composable
private fun VideoControls(spec: CameraSpec?, mode: VideoMode) {
    val zoom by Cam.zoom.collectAsState()
    val bitrate by Cam.bitrate.collectAsState()
    val lenses by Cam.lenses.collectAsState()
    Chips("Lens") {
        // The lens in use is the last one whose zoom has been reached.
        val active = lenses.lastOrNull { it.front == mode.front && zoom >= it.zoom - 0.01f }
        for (l in lenses) Chip(l.label, l == active) { Cam.setLens(l) }
    }
    if (spec != null && spec.maxZoom > spec.minZoom) {
        ResetLabel("Zoom  %.1fx".format(zoom)) { Cam.zoom.value = 1f.coerceIn(spec.minZoom, spec.maxZoom) }
        // Even steps feel even: the slider moves the zoom by a constant factor.
        Slider(
            value = ln(zoom.coerceIn(spec.minZoom, spec.maxZoom)),
            onValueChange = { Cam.zoom.value = exp(it).coerceIn(spec.minZoom, spec.maxZoom) },
            valueRange = ln(spec.minZoom)..ln(spec.maxZoom),
        )
    }
    Chips("Resolution") {
        for (h in spec?.heights?.keys.orEmpty().sorted())
            Chip(Cam.heightLabel(h), mode.height == h) { Cam.setMode(mode.copy(height = h)) }
    }
    Chips("Frame rate") {
        for (f in listOf(30, 60)) if (f == 30 || spec?.supports(mode.height, f) == true)
            Chip("$f fps", mode.fps == f) { Cam.setMode(mode.copy(fps = f)) }
    }
    Chips("Bitrate") {
        for (b in Cam.BITRATES) Chip(if (b == Cam.AUTO_BITRATE) "Auto" else "$b Mbps", bitrate == b) { Cam.setBitrate(b) }
    }
    Chips("Format") {
        Chip("H.264", !mode.hevc) { Cam.setMode(mode.copy(hevc = false)) }
        Chip("HEVC", mode.hevc) { Cam.setMode(mode.copy(hevc = true)) }
    }
}

@Composable
private fun MoreControls(spec: CameraSpec?) {
    val torch by Cam.torch.collectAsState()
    val mirror by Cam.mirror.collectAsState()
    val rotate by Cam.rotate.collectAsState()
    val lowLight by Cam.lowLight.collectAsState()
    Chips("Picture") {
        Chip("Low light boost", lowLight) { Cam.setLowLight(!lowLight) }
        if (spec?.hasTorch == true) Chip("Torch", torch) { Cam.torch.value = !torch }
        Chip("Mirror", mirror) { Cam.setMirror(!mirror) }
    }
    if (lowLight) Text("In the dark the frame rate may drop, so the picture stays clean instead of grainy.",
        style = MaterialTheme.typography.bodySmall)
    Chips("Rotation") {
        Chip("Auto", rotate == Cam.ROTATE_AUTO) { Cam.setRotate(Cam.ROTATE_AUTO) }
        for (d in listOf(0, 90, 180, 270)) Chip("$d°", rotate == d) { Cam.setRotate(d) }
    }
}

/** A slider's name and value; a double tap anywhere on the line puts the setting back. */
@Composable
fun ResetLabel(text: String, reset: () -> Unit) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        modifier = Modifier
            .fillMaxWidth()
            .pointerInput(reset) { detectTapGestures(onDoubleTap = { reset() }) }
            .padding(vertical = 6.dp),
    )
}

/** A slider that moves by a constant factor per step, for ISO and shutter speed. */
@Composable
private fun LogSlider(value: Double, min: Double, max: Double, enabled: Boolean, onChange: (Double) -> Unit) {
    Slider(
        value = ln(value.coerceIn(min, max)).toFloat(),
        onValueChange = { onChange(exp(it.toDouble())) },
        valueRange = ln(min).toFloat()..ln(max).toFloat(),
        enabled = enabled,
    )
}

@Composable
private fun ManualControls(spec: CameraSpec?, mode: VideoMode) {
    val focusLock by Cam.focusLock.collectAsState()
    val exposureLock by Cam.exposureLock.collectAsState()
    Chips("Locks") {
        Chip("Lock focus", focusLock) { Cam.focusLock.value = !focusLock }
        Chip("Lock exposure", exposureLock) { Cam.exposureLock.value = !exposureLock }
    }
    val m = spec?.manual ?: return
    val on by Manual.on.collectAsState()
    val iso by Manual.iso.collectAsState()
    val shutter by Manual.shutter.collectAsState()
    val ev by Manual.ev.collectAsState()
    val wb by Manual.whiteBalance.collectAsState()
    val focus by Manual.focus.collectAsState()

    if (m.sensor) {
        Chips("Exposure") {
            Chip("Automatic", !on) { Manual.setOn(false) }
            Chip("Manual", on) { Manual.setOn(true) }
        }
        if (on) {
            ResetLabel("ISO  $iso") { Manual.setIso(400, m) }
            LogSlider(iso.toDouble(), m.isoMin.toDouble(), m.isoMax.toDouble(), true) { Manual.setIso(it.toInt(), m) }
            val longest = minOf(m.shutterMax, 1_000_000_000L / mode.fps)
            ResetLabel("Shutter  ${Manual.shutterText(shutter)}") { Manual.setShutter(1_000_000_000L / (2 * mode.fps), m, mode.fps) }
            LogSlider(shutter.toDouble(), m.shutterMin.toDouble(), longest.toDouble(), true) { Manual.setShutter(it.toLong(), m, mode.fps) }
        }
    }
    if (!on && m.evMax > m.evMin) {
        ResetLabel("Brightness  %+.1f EV".format(ev * m.evStep)) { Manual.setEv(0, m) }
        Slider(
            value = ev.toFloat(),
            onValueChange = { Manual.setEv(Math.round(it), m) },
            valueRange = m.evMin.toFloat()..m.evMax.toFloat(),
            steps = (m.evMax - m.evMin - 1).coerceAtLeast(0),
        )
    }
    if (m.whiteBalances.size > 1) {
        Chips("White balance") {
            for (id in m.whiteBalances) Chip(ManualSpec.WHITE_BALANCE_NAMES[id] ?: "?", wb == id) { Manual.setWhiteBalance(id) }
        }
    }
    if (m.focusMax > 0f) {
        Cam.zoom.collectAsState().value // the lens follows the zoom
        val max = Cam.focusMax()
        if (max <= 0f) {
            Chips("Focus") {
                Text("Not supported for the selected lens", style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            Chips("Focus") {
                Chip("Automatic", focus < 0f) { Manual.setFocus(-1f, max) }
                Chip("Manual", focus >= 0f) { if (focus < 0f) Manual.setFocus(Manual.liveFocus.coerceIn(0f, max), max) }
            }
            if (focus >= 0f) {
                val shown = focus.coerceAtMost(max)
                ResetLabel("Focus at  ${Manual.focusText(shown)}") { Manual.setFocus(-1f, max) }
                Slider(value = shown, onValueChange = { Manual.setFocus(it, max) }, valueRange = 0f..max)
            }
        }
    }
}

@Composable
private fun Chips(title: String, content: @Composable () -> Unit) {
    Text(title, style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { content() }
}

@Composable
private fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(selected = selected, onClick = onClick, label = { Text(label) })
}

@Composable
private fun Preview(mode: VideoMode) {
    val context = LocalContext.current
    val portrait = LocalConfiguration.current.orientation == Configuration.ORIENTATION_PORTRAIT
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        AndroidView(
            factory = { PreviewView(it) },
            modifier = Modifier
                .heightIn(max = 340.dp)
                .aspectRatio(if (portrait) 9f / 16f else 16f / 9f, matchHeightConstraintsFirst = portrait)
                .clip(RoundedCornerShape(12.dp))
                .pointerInput(mode.front) {
                    detectTapGestures { at ->
                        Cam.focusPoint.value = toSensor(context, mode.front, at.x / size.width, at.y / size.height)
                    }
                },
        )
    }
}

/** Shows [Cam.previewTexture] while it is on screen. */
private class PreviewView(context: Context) : TextureView(context), TextureView.SurfaceTextureListener {
    private var attached = false

    init {
        surfaceTextureListener = this
    }

    // The texture is ours and shared, so the view only borrows it.
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!attached) {
            attached = true
            setSurfaceTexture(Cam.previewTexture)
        }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        Cam.previewVisible.value = isVisible
    }

    override fun onDetachedFromWindow() {
        Cam.previewVisible.value = false
        super.onDetachedFromWindow()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        // The texture is upright for the phone's natural position; turn it when the screen is turned.
        val w = width.toFloat()
        val h = height.toFloat()
        val turn = display?.rotation ?: Surface.ROTATION_0
        setTransform(Matrix().apply {
            when (turn) {
                Surface.ROTATION_90, Surface.ROTATION_270 -> {
                    postRotate(if (turn == Surface.ROTATION_90) 270f else 90f, w / 2, h / 2)
                    postScale(w / h, h / w, w / 2, h / 2)
                }
                Surface.ROTATION_180 -> postRotate(180f, w / 2, h / 2)
            }
        })
    }

    override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) = Unit
    override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) = Unit
    override fun onSurfaceTextureDestroyed(t: SurfaceTexture) = false   // keep it for the next view
    override fun onSurfaceTextureUpdated(t: SurfaceTexture) = Unit
}

/** Turns a position in the upright preview into one on the sensor, which is mounted sideways. */
private fun toSensor(context: Context, front: Boolean, px: Float, y: Float): FocusPoint {
    val spec = Cam.spec(front) ?: return FocusPoint(0.5f, 0.5f)
    val display = context.display.rotation * 90
    val turn = if (front) (spec.sensorOrientation + display) % 360 else (spec.sensorOrientation - display + 360) % 360
    val x = if (front) 1 - px else px        // the front preview is mirrored
    val (sx, sy) = when (turn) {
        90 -> y to 1 - x
        180 -> 1 - x to 1 - y
        270 -> 1 - y to x
        else -> x to y
    }
    // Video uses a 16:9 strip from the middle of a taller sensor.
    val strip = (9f / 16f * spec.sensorWidth / spec.sensorHeight).coerceAtMost(1f)
    return FocusPoint(sx.coerceIn(0f, 1f), 0.5f + (sy.coerceIn(0f, 1f) - 0.5f) * strip)
}

/** Covers everything with black to save power and heat while the phone is on a stand. */
@Composable
fun DimOverlay(onExit: () -> Unit) {
    val activity = LocalContext.current as? MainActivity
    DisposableEffect(Unit) {
        activity?.setBrightness(0.01f)
        onDispose { activity?.setBrightness(-1f) }
    }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) { detectTapGestures { onExit() } },
        contentAlignment = Alignment.Center,
    ) {
        Text("Tap to wake", color = Color(0xFF444444), textAlign = TextAlign.Center)
    }
}
