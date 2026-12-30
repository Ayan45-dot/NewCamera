package app.cam

import android.Manifest.permission.*
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.view.*
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.camera.core.*
import androidx.camera.core.resolutionselector.*
import androidx.camera.extensions.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.camera.view.PreviewView
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.*

private val modes = listOf("VIDEO" to 0, "PHOTO" to 0, "PORTRAIT" to ExtensionMode.BOKEH, "NIGHT" to ExtensionMode.NIGHT,
    "HDR" to ExtensionMode.HDR, "RETOUCH" to ExtensionMode.FACE_RETOUCH, "BURST" to 0, "QR" to 0)
private val accent = Color(0xFFFFD60A)

class MainActivity : ComponentActivity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContent { MaterialTheme(colorScheme = darkColorScheme(primary = accent)) {
            var ok by remember { mutableStateOf(checkSelfPermission(CAMERA) == PackageManager.PERMISSION_GRANTED) }
            val ask = rememberLauncherForActivityResult(RequestMultiplePermissions()) { ok = it[CAMERA] == true }
            LaunchedEffect(Unit) { if (!ok) ask.launch(arrayOf(CAMERA, RECORD_AUDIO)) }
            if (ok) CameraScreen() else Box(Modifier.fillMaxSize(), Alignment.Center) {
                Button({ ask.launch(arrayOf(CAMERA, RECORD_AUDIO)) }) { Text("Allow camera") }
            }
        } }
    }

    private fun values(type: String) = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, "CAM_${System.currentTimeMillis()}")
        put(MediaStore.MediaColumns.MIME_TYPE, type)
        put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/Camera")
    }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    @Composable
    fun CameraScreen() {
        var mode by remember { mutableIntStateOf(1) }
        var front by remember { mutableStateOf(false) }
        var flash by remember { mutableIntStateOf(ImageCapture.FLASH_MODE_OFF) }
        var wide by remember { mutableStateOf(false) }
        var grid by remember { mutableStateOf(false) }
        var timer by remember { mutableIntStateOf(0) }
        var count by remember { mutableIntStateOf(0) }
        var exposure by remember { mutableFloatStateOf(0f) }
        var camera by remember { mutableStateOf<Camera?>(null) }
        var rec by remember { mutableStateOf<Recording?>(null) }
        var last by remember { mutableStateOf<Uri?>(null) }
        var code by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
        val view = remember { PreviewView(this) }
        val photo = remember { mutableStateOf<ImageCapture?>(null) }
        val video = remember { mutableStateOf<VideoCapture<Recorder>?>(null) }
        val scanner = remember { BarcodeScanning.getClient() }
        val name = modes[mode].first

        DisposableEffect(Unit) {
            val l = object : OrientationEventListener(this@MainActivity) {
                override fun onOrientationChanged(d: Int) {
                    if (d < 0) return
                    val r = when (d) { in 45..134 -> Surface.ROTATION_270; in 135..224 -> Surface.ROTATION_180; in 225..314 -> Surface.ROTATION_90; else -> Surface.ROTATION_0 }
                    photo.value?.targetRotation = r; video.value?.targetRotation = r
                }
            }
            l.enable(); onDispose { l.disable(); rec?.stop() }
        }

        LaunchedEffect(mode, front, wide) {
            val future = ProcessCameraProvider.getInstance(this@MainActivity)
            future.addListener({
                val provider = future.get()
                val ext = ExtensionsManager.getInstanceAsync(this@MainActivity, provider)
                ext.addListener({
                    var selector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                    val e = modes[mode].second
                    if (e != 0) {
                        if (ext.get().isExtensionAvailable(selector, e)) selector = ext.get().getExtensionEnabledCameraSelector(selector, e)
                        else toast("${modes[mode].first} isn't available on this camera")
                    }
                    val res = ResolutionSelector.Builder().setAspectRatioStrategy(
                        if (wide) AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY else AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY).build()
                    val preview = Preview.Builder().setResolutionSelector(res).build()
                    preview.setSurfaceProvider(view.surfaceProvider)
                    photo.value = null; video.value = null; code = ""; exposure = 0f
                    val second: UseCase = when (modes[mode].first) {
                        "VIDEO" -> VideoCapture.withOutput(Recorder.Builder().setQualitySelector(
                            QualitySelector.fromOrderedList(listOf(Quality.UHD, Quality.FHD, Quality.HD))).build()).also { video.value = it }
                        "QR" -> ImageAnalysis.Builder().build().also { a ->
                            a.setAnalyzer(mainExecutor) { p ->
                                val img = p.image
                                if (img == null) p.close() else scanner.process(InputImage.fromMediaImage(img, p.imageInfo.rotationDegrees))
                                    .addOnSuccessListener { l -> l.firstOrNull()?.rawValue?.let { code = it } }
                                    .addOnCompleteListener { p.close() }
                            }
                        }
                        else -> ImageCapture.Builder().setResolutionSelector(res).build().also { photo.value = it }
                    }
                    provider.unbindAll()
                    camera = provider.bindToLifecycle(this@MainActivity, selector, preview, second)
                }, mainExecutor)
            }, mainExecutor)
        }

        fun snap(left: Int) {
            val cap = photo.value ?: run { busy = false; return }
            cap.flashMode = flash
            val out = ImageCapture.OutputFileOptions.Builder(contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values("image/jpeg")).build()
            cap.takePicture(out, mainExecutor, object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(r: ImageCapture.OutputFileResults) { last = r.savedUri; if (left > 1) snap(left - 1) else busy = false }
                override fun onError(e: ImageCaptureException) { busy = false; toast("Capture failed") }
            })
        }

        fun shutter() {
            if (rec != null) { rec?.stop(); rec = null; return }
            if (busy || name == "QR") return
            busy = true
            scope.launch {
                for (i in timer downTo 1) { count = i; delay(1000) }
                count = 0
                if (name == "VIDEO") {
                    video.value?.let { v ->
                        val out = MediaStoreOutputOptions.Builder(contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI).setContentValues(values("video/mp4")).build()
                        var p = v.output.prepareRecording(this@MainActivity, out)
                        if (checkSelfPermission(RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) p = p.withAudioEnabled()
                        rec = p.start(mainExecutor) { if (it is VideoRecordEvent.Finalize && !it.hasError()) last = it.outputResults.outputUri }
                    }
                    busy = false
                } else snap(if (name == "BURST") 10 else 1)
            }
        }

        @Composable fun Chip(text: String, on: Boolean = false, click: () -> Unit) =
            Text(text, Modifier.clip(CircleShape).background(Color(0x66000000)).clickable(onClick = click).padding(14.dp, 8.dp), color = if (on) accent else Color.White)

        Column(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().padding(8.dp), Arrangement.SpaceBetween) {
                Chip(listOf("Flash auto", "Flash on", "Flash off")[flash], flash != 2) { flash = (flash + 1) % 3; camera?.cameraControl?.enableTorch(name == "VIDEO" && flash == 1) }
                Chip("Timer ${timer}s", timer > 0) { timer = when (timer) { 0 -> 3; 3 -> 10; else -> 0 } }
                Chip("Grid", grid) { grid = !grid }
                Chip(if (wide) "16:9" else "4:3") { if (rec == null) wide = !wide }
            }
            Box(Modifier.weight(1f).fillMaxWidth(), Alignment.Center) {
                AndroidView({ view }, Modifier.fillMaxSize())
                Box(Modifier.fillMaxSize()
                    .pointerInput(Unit) { detectTapGestures { o -> camera?.cameraControl?.startFocusAndMetering(
                        FocusMeteringAction.Builder(view.meteringPointFactory.createPoint(o.x, o.y)).build()) } }
                    .pointerInput(Unit) { detectTransformGestures { _, _, z, _ -> camera?.let { c ->
                        c.cameraControl.setZoomRatio((c.cameraInfo.zoomState.value?.zoomRatio ?: 1f) * z) } } })
                if (grid) Canvas(Modifier.fillMaxSize()) {
                    for (i in 1..2) {
                        val x = size.width * i / 3; val y = size.height * i / 3
                        drawLine(Color.White.copy(.4f), center.copy(x, 0f), center.copy(x, size.height))
                        drawLine(Color.White.copy(.4f), center.copy(0f, y), center.copy(size.width, y))
                    }
                }
                if (count > 0) Text("$count", fontSize = 96.sp, color = Color.White)
                if (rec != null) Text("● REC", Modifier.align(Alignment.TopCenter), color = Color.Red)
                if (code.isNotEmpty()) Box(Modifier.align(Alignment.TopCenter)) { Chip(code) {
                    (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("QR", code)); toast("Copied") } }
                Row(Modifier.align(Alignment.BottomCenter).padding(8.dp), Arrangement.spacedBy(8.dp)) {
                    for (z in listOf(0.6f, 1f, 2f, 5f)) Chip("${z}×") {
                        camera?.let { c -> c.cameraInfo.zoomState.value?.let { s -> c.cameraControl.setZoomRatio(z.coerceIn(s.minZoomRatio, s.maxZoomRatio)) } }
                    }
                }
            }
            camera?.cameraInfo?.exposureState?.takeIf { it.isExposureCompensationSupported }?.let { s ->
                Slider(exposure, { exposure = it; camera?.cameraControl?.setExposureCompensationIndex(it.toInt()) }, Modifier.padding(horizontal = 32.dp),
                    valueRange = s.exposureCompensationRange.lower.toFloat()..s.exposureCompensationRange.upper.toFloat())
            }
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp), Arrangement.spacedBy(4.dp)) {
                modes.forEachIndexed { i, m -> Chip(m.first, i == mode) { if (rec == null && !busy) mode = i } }
            }
            Row(Modifier.fillMaxWidth().padding(16.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                Chip("Gallery") { last?.let { startActivity(Intent(Intent.ACTION_VIEW, it).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) } ?: toast("Nothing captured yet") }
                Box(Modifier.size(78.dp).border(4.dp, Color.White, CircleShape).padding(if (rec != null) 22.dp else 8.dp)
                    .clip(CircleShape).background(if (name == "VIDEO") Color.Red else Color.White).clickable { shutter() })
                Chip("Flip") { if (rec == null && !busy) front = !front }
            }
        }
    }
}
