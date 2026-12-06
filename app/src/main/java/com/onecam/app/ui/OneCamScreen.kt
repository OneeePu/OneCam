package com.onecam.app.ui

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.ViewGroup
import androidx.camera.video.Quality
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.CenterFocusStrong
import androidx.compose.material.icons.filled.FlashAuto
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.HdrOff
import androidx.compose.material.icons.filled.HdrOn
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.onecam.app.camera.AspectOption
import com.onecam.app.camera.CaptureMode
import com.onecam.app.camera.FlashMode
import com.onecam.app.camera.HdrSupport
import com.onecam.app.camera.LensInfo
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

@Composable
fun OneCamScreen(
    hasCameraPermission: Boolean,
    hasAudioPermission: Boolean,
    hasStoragePermission: Boolean,
    storageRequired: Boolean,
    canAskAgain: Boolean,
    onRequestPermissions: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        if (!hasCameraPermission) {
            PermissionGate(
                canAskAgain = canAskAgain,
                onRequestPermissions = onRequestPermissions,
                onOpenSettings = onOpenSettings,
            )
        } else if (storageRequired && !hasStoragePermission) {
            StorageGate(
                canAskAgain = canAskAgain,
                onRequestPermissions = onRequestPermissions,
                onOpenSettings = onOpenSettings,
            )
        } else {
            CameraContent(audioAllowed = hasAudioPermission)
        }
    }
}

@Composable
private fun PermissionGate(
    canAskAgain: Boolean,
    onRequestPermissions: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            imageVector = Icons.Default.PhotoCamera,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(64.dp),
        )
        Spacer(Modifier.height(16.dp))
        Text(
            text = "OneCam butuh izin kamera",
            color = Color.White,
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Mikrofon opsional: video tetap direkam tanpa audio bila ditolak.",
            color = Color(0xFFBDBDBD),
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodySmall,
        )
        Spacer(Modifier.height(24.dp))
        if (canAskAgain) {
            Button(onClick = onRequestPermissions) {
                Text("Beri izin")
            }
        } else {
            Text(
                text = "Izin ditolak permanen. Aktifkan lewat pengaturan aplikasi.",
                color = Color(0xFFFFB4AB),
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodySmall,
            )
            Spacer(Modifier.height(16.dp))
            Button(onClick = onOpenSettings) {
                Text("Buka pengaturan")
            }
        }
    }
}

@Composable
private fun StorageGate(
    canAskAgain: Boolean,
    onRequestPermissions: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "OneCam butuh izin penyimpanan untuk menyimpan foto di galeri",
            color = Color.White,
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(Modifier.height(24.dp))
        Button(onClick = if (canAskAgain) onRequestPermissions else onOpenSettings) {
            Text(if (canAskAgain) "Beri izin" else "Buka pengaturan")
        }
    }
}

@Composable
private fun CameraContent(
    audioAllowed: Boolean,
    viewModel: CameraViewModel = viewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var screenFlash by remember { mutableStateOf(false) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    DisposableEffect(Unit) {
        viewModel.bindScreenFlash(
            apply = { durationMs: Long, onApplied: () -> Unit ->
                // Callback CameraX bisa datang dari thread non-main.
                mainHandler.post {
                    screenFlash = true
                    // Pastikan frame putih sudah tergambar sebelum capture.
                    mainHandler.postDelayed(onApplied, 120L)
                    // Jaring aman bila clear() tidak dipanggil.
                    mainHandler.postDelayed(
                        { screenFlash = false },
                        durationMs.coerceAtLeast(400L) + 400L,
                    )
                }
            },
            clear = {
                mainHandler.post { screenFlash = false }
            },
        )
        onDispose { mainHandler.removeCallbacksAndMessages(null) }
    }

    val previewView = remember {
        PreviewView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }

    DisposableEffect(previewView, lifecycleOwner) {
        viewModel.attachPreview(previewView, lifecycleOwner)
        onDispose { viewModel.detachPreview() }
    }

    // Rotasi layar tanpa recreate Activity: teruskan ke use case.
    DisplayRotationEffect { rotation -> viewModel.onRotationChanged(rotation) }

    Box(Modifier.fillMaxSize()) {
        AndroidView(
            factory = { previewView },
            modifier = Modifier.fillMaxSize(),
        )

        // Lapisan gesture di atas PreviewView: view Android bisa menelan gesture,
        // jadi pointerInput harus berada di atasnya. Tap = fokus, pinch = zoom.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        viewModel.tapToFocus(offset.x, offset.y)
                    }
                }
                .pointerInput(Unit) {
                    detectTransformGestures { _, _, zoom, _ ->
                        if (zoom != 1f) viewModel.zoomBy(zoom)
                    }
                },
        )

        if (state.isLoading) {
            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.Center),
                color = MaterialTheme.colorScheme.primary,
            )
        }

        state.focus?.let { focus ->
            FocusRing(
                focus = focus,
                onFinished = viewModel::clearFocus,
            )
        }

        // Overlay hitung mundur
        if (state.countdown > 0) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0x66000000)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = state.countdown.toString(),
                    color = Color.White,
                    fontSize = 96.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }

        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .padding(12.dp)
                // Cegah tap pada area kosong panel ikut memicu tap-to-focus.
                .pointerInput(Unit) { detectTapGestures { } },
        ) {
            CapabilityBanner(state)
            if (state.isRecording) {
                Spacer(Modifier.height(8.dp))
                RecordingBadge(
                    label = state.recordingLabel,
                    qualityLabel = state.videoQuality?.label,
                    fps = state.videoFps,
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (state.zoomChips.size > 1) {
                    ZoomChipRow(
                        chips = state.zoomChips,
                        selectedLensIndex = state.selectedLensIndex,
                        onSelect = viewModel::selectLens,
                    )
                } else {
                    LensSelector(
                        lenses = state.lenses,
                        selectedIndex = state.selectedLensIndex,
                        onSelect = viewModel::selectLens,
                    )
                }
                IconAction(
                    icon = Icons.Default.Cameraswitch,
                    label = "Balik",
                    active = state.isFront,
                    onClick = viewModel::toggleFrontCamera,
                )
            }
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Color(0x99000000))
                .padding(horizontal = 16.dp, vertical = 12.dp)
                // Cegah tap pada area kosong panel ikut memicu tap-to-focus.
                .pointerInput(Unit) { detectTapGestures { } },
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (state.maxZoom > state.minZoom + 0.01f) {
                ZoomSlider(state = state, onZoom = viewModel::setZoom)
                Spacer(Modifier.height(6.dp))
            }
            if (state.mode == CaptureMode.PHOTO) {
                AspectRow(
                    aspect = state.aspect,
                    enabled = !state.isRecording,
                    onAspect = viewModel::setAspect,
                )
            } else {
                VideoOptionsRow(
                    state = state,
                    enabled = !state.isRecording && !state.isCapturing && !state.isBinding,
                    onQuality = viewModel::setVideoQuality,
                    onFps = viewModel::setVideoFps,
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (state.mode == CaptureMode.PHOTO) {
                    FlashAction(state = state, onClick = viewModel::cycleFlash)
                } else {
                    // Flash tidak dipakai saat rekaman video: ruang kosong
                    // menjaga shutter tetap di tengah.
                    Spacer(Modifier.width(56.dp))
                }
                ShutterButton(
                    mode = state.mode,
                    isRecording = state.isRecording,
                    isCapturing = state.isCapturing,
                    // Lensa tanpa dukungan rekaman tidak boleh seolah bisa
                    // merekam; tombol dinonaktifkan, bukan gagal saat ditekan.
                    supported = !state.isBinding &&
                        (state.mode == CaptureMode.PHOTO || state.canRecord),
                    countdown = state.countdown,
                    onClick = {
                        when {
                            // Ketuk lagi saat hitung mundur = batalkan.
                            state.countdown > 0 -> viewModel.cancelCountdown()
                            state.mode == CaptureMode.PHOTO -> viewModel.capturePhoto()
                            else -> viewModel.toggleRecording(audioAllowed)
                        }
                    },
                )
                if (state.mode == CaptureMode.PHOTO) {
                    HdrAction(state = state, onClick = viewModel::toggleHdr)
                } else {
                    Spacer(Modifier.width(56.dp))
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (state.mode == CaptureMode.PHOTO) {
                    IconAction(
                        icon = timerIcon(state.timerSeconds),
                        label = timerLabel(state.timerSeconds),
                        active = state.timerSeconds > 0,
                        onClick = viewModel::cycleTimer,
                    )
                }
                ModeSwitch(
                    mode = state.mode,
                    enabled = !state.isRecording,
                    onMode = viewModel::setMode,
                )
            }
        }

        // Overlay screen flash kamera depan: putih penuh selama capture.
        AnimatedVisibility(
            visible = screenFlash,
            enter = fadeIn(tween(60)),
            exit = fadeOut(tween(160)),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.White)
            )
        }

        state.error?.let { message ->
            Snackbar(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(12.dp),
                action = {
                    TextButton(onClick = viewModel::consumeError) {
                        Text("Tutup")
                    }
                },
            ) { Text(message) }
        }

        state.message?.let { message ->
            LaunchedEffect(message) {
                delay(2200)
                viewModel.consumeMessage()
            }
            Snackbar(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(12.dp),
            ) { Text(message) }
        }
    }
}

@Composable
private fun DisplayRotationEffect(onRotation: (Int) -> Unit) {
    val context = LocalContext.current
    DisposableEffect(context) {
        val manager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                // DisplayManager.getDisplay tersedia sejak API 17 (context.display API 30).
                val rotation = manager.getDisplay(Display.DEFAULT_DISPLAY)?.rotation
                if (rotation != null) onRotation(rotation)
            }
        }
        manager.registerDisplayListener(listener, null)
        val initial = manager.getDisplay(Display.DEFAULT_DISPLAY)?.rotation
        if (initial != null) onRotation(initial)
        onDispose { manager.unregisterDisplayListener(listener) }
    }
}

@Composable
private fun FocusRing(
    focus: FocusIndicator,
    onFinished: () -> Unit,
) {
    val scale = remember { Animatable(1.6f) }
    val alpha = remember { Animatable(1f) }
    val density = LocalDensity.current
    val sizePx = with(density) { 64.dp.toPx() }

    LaunchedEffect(focus.id) {
        scale.snapTo(1.6f)
        alpha.snapTo(1f)
        scale.animateTo(1f, tween(durationMillis = 220, easing = FastOutSlowInEasing))
        delay(700)
        alpha.animateTo(0f, tween(durationMillis = 300))
        onFinished()
    }

    val color = if (focus.focused) Color(0xFFFFD54F) else Color.White

    Box(
        modifier = Modifier
            // Titik ketuk masih relatif terhadap Box preview penuh; geser
            // sebesar offset Box agar posisi ring tetap akurat.
            .offset {
                IntOffset(
                    (focus.x - sizePx / 2f).roundToInt(),
                    (focus.y - sizePx / 2f).roundToInt(),
                )
            }
            .size(64.dp)
            .graphicsLayer {
                scaleX = scale.value
                scaleY = scale.value
                this.alpha = alpha.value
            }
            .border(2.dp, color, RoundedCornerShape(8.dp)),
    )
}

@Composable
private fun CapabilityBanner(state: CameraUiState) {
    val lens = state.selectedLens ?: return
    val caps = lens.capabilities
    val parts = buildList {
        if (state.mode == CaptureMode.PHOTO) {
            if (state.photoSizeLabel != null) add(state.photoSizeLabel)
        } else {
            // Jangan tampilkan 4K dari StreamConfigurationMap: rekaman dibatasi
            // FHD, jadi label harus sama dengan yang benar-benar direkam.
            state.videoQuality?.let { quality ->
                add("${quality.width}x${quality.height}")
            }
            state.videoFps?.let { add("${it}fps") }
        }
        if (caps.supportsAutoFocus) add("AF") else add("Fokus tetap")
        // HDR hanya jalur foto; menampilkan labelnya saat mode video menyesatkan.
        if (state.mode == CaptureMode.PHOTO && state.canShowHdr) {
            add(
                when (state.hdrSupported) {
                    HdrSupport.EXTENSION -> "HDR ext"
                    HdrSupport.SCENE_MODE -> "HDR scene"
                    HdrSupport.NONE -> ""
                }
            )
        }
        if (lens.isFront) {
            add("Depan")
        } else if (caps.hasFlash && state.mode == CaptureMode.PHOTO) {
            add("Flash")
        }
    }.filter { it.isNotBlank() }

    Text(
        text = parts.joinToString(" · "),
        color = Color(0xFFE0E0E0),
        style = MaterialTheme.typography.labelSmall,
        modifier = Modifier
            .background(Color(0x66000000), RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

@Composable
private fun LensSelector(
    lenses: List<LensInfo>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        lenses.forEachIndexed { index, lens ->
            val selected = index == selectedIndex
            OutlinedButton(
                onClick = { onSelect(index) },
                shape = RoundedCornerShape(20.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = if (selected) Color.Black else Color.White,
                    containerColor = if (selected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        Color(0x66000000)
                    },
                ),
            ) {
                Icon(
                    imageVector = if (lens.isFront) {
                        Icons.Default.Cameraswitch
                    } else {
                        Icons.Default.PhotoCamera
                    },
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "%.1fmm".format(lens.focalLength),
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun ZoomChipRow(
    chips: List<ZoomChip>,
    selectedLensIndex: Int,
    onSelect: (Int) -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        chips.forEach { chip ->
            val selected = chip.lensIndex == selectedLensIndex
            TextButton(
                onClick = { onSelect(chip.lensIndex) },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                colors = ButtonDefaults.textButtonColors(
                    contentColor = if (selected) Color.Black else Color.White,
                    containerColor = if (selected) Color.White else Color(0x66000000),
                ),
                shape = CircleShape,
            ) {
                Text(chip.label, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun AspectRow(
    aspect: AspectOption,
    enabled: Boolean,
    onAspect: (AspectOption) -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AspectOption.entries.forEach { option ->
            val selected = option == aspect
            TextButton(
                onClick = { onAspect(option) },
                enabled = enabled,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                colors = ButtonDefaults.textButtonColors(
                    contentColor = if (selected) Color.Black else Color.White,
                    disabledContentColor = Color(0x66FFFFFF),
                    containerColor = if (selected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        Color(0x66000000)
                    },
                ),
                shape = RoundedCornerShape(12.dp),
            ) {
                Text(option.label, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

/**
 * Slider zoom linier. Rentangnya selalu dari [CameraUiState.minZoom] /
 * [maxZoom] yang dilaporkan ZoomState, sehingga tidak bisa melewati batas
 * yang didukung kamera.
 */
@Composable
private fun ZoomSlider(
    state: CameraUiState,
    onZoom: (Float) -> Unit,
) {
    val span = state.maxZoom - state.minZoom
    if (span <= 0.01f) return
    val linear = ((state.zoomRatio - state.minZoom) / span).coerceIn(0f, 1f)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = String.format(java.util.Locale.US, "%.1fx", state.zoomRatio),
            color = Color.White,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.width(44.dp),
        )
        Slider(
            value = linear,
            onValueChange = onZoom,
            modifier = Modifier.weight(1f),
        )
    }
}

/**
 * Baris opsi rekaman: resolusi (dari QualitySelector, ≤ FHD) dan FPS (15/30
 * dari rentang AE). Opsi yang tidak didukung device tidak pernah muncul.
 */
@Composable
private fun VideoOptionsRow(
    state: CameraUiState,
    enabled: Boolean,
    onQuality: (Quality) -> Unit,
    onFps: (Int) -> Unit,
) {
    if (state.videoQualities.isEmpty()) {
        Text(
            text = "Lensa ini tidak mendukung rekaman video",
            color = Color(0xFFFFB4AB),
            style = MaterialTheme.typography.labelSmall,
        )
        return
    }

    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            state.videoQualities.forEach { option ->
                val selected = option.quality == state.videoQuality?.quality
                TextButton(
                    onClick = { onQuality(option.quality) },
                    enabled = enabled,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = if (selected) Color.Black else Color.White,
                        disabledContentColor = Color(0x66FFFFFF),
                        containerColor = if (selected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            Color(0x66000000)
                        },
                    ),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(option.label, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        if (state.videoFpsOptions.size > 1) {
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                state.videoFpsOptions.forEach { fps ->
                    val selected = fps == state.videoFps
                    TextButton(
                        onClick = { onFps(fps) },
                        enabled = enabled,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = if (selected) Color.Black else Color.White,
                            disabledContentColor = Color(0x66FFFFFF),
                            containerColor = if (selected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                Color(0x66000000)
                            },
                        ),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("${fps}fps", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}

/** Indikator rekaman: titik merah, durasi, dan format yang sedang dipakai. */
@Composable
private fun RecordingBadge(
    label: String,
    qualityLabel: String?,
    fps: Int?,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .background(Color(0xCC000000), RoundedCornerShape(16.dp))
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Box(
            Modifier
                .size(10.dp)
                .background(Color(0xFFE53935), CircleShape)
        )
        Text(
            text = label,
            color = Color.White,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
        )
        val suffix = buildList {
            qualityLabel?.let { add(it) }
            fps?.let { add("${it}fps") }
        }.joinToString(" ")
        if (suffix.isNotBlank()) {
            Text(
                text = suffix,
                color = Color(0xFFE0E0E0),
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

@Composable
private fun FlashAction(
    state: CameraUiState,
    onClick: () -> Unit,
) {
    if (state.isFront) {
        IconAction(
            icon = if (state.screenFlashEnabled) {
                Icons.Default.FlashOn
            } else {
                Icons.Default.FlashOff
            },
            label = if (state.screenFlashEnabled) "Layar" else "Off",
            active = state.screenFlashEnabled,
            onClick = onClick,
        )
        return
    }

    if (!state.canShowFlash) {
        // Lensa belakang tanpa flash: kontrol disembunyikan.
        Spacer(Modifier.width(56.dp))
        return
    }

    val icon = when (state.flashMode) {
        FlashMode.OFF -> Icons.Default.FlashOff
        FlashMode.AUTO -> Icons.Default.FlashAuto
        FlashMode.ON -> Icons.Default.FlashOn
    }
    IconAction(
        icon = icon,
        label = when (state.flashMode) {
            FlashMode.OFF -> "Off"
            FlashMode.AUTO -> "Auto"
            FlashMode.ON -> "On"
        },
        active = state.flashMode != FlashMode.OFF,
        onClick = onClick,
    )
}

@Composable
private fun HdrAction(
    state: CameraUiState,
    onClick: () -> Unit,
) {
    if (!state.canShowHdr) {
        // Tidak ada ekstensi HDR maupun scene mode HDR: tombol disembunyikan,
        // spacer menjaga tata letak shutter tetap di tengah.
        Spacer(Modifier.width(56.dp))
        return
    }
    IconAction(
        icon = if (state.hdrEnabled) Icons.Default.HdrOn else Icons.Default.HdrOff,
        label = "HDR",
        active = state.hdrEnabled,
        onClick = onClick,
    )
}

@Composable
private fun IconAction(
    icon: ImageVector,
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .background(
                    color = if (active) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        Color(0x33FFFFFF)
                    },
                    shape = CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            TextButton(
                onClick = onClick,
                contentPadding = PaddingValues(0.dp),
                shape = CircleShape,
                modifier = Modifier.size(44.dp),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = if (active) Color.Black else Color.White,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
        Spacer(Modifier.height(2.dp))
        Text(
            text = label,
            color = if (active) MaterialTheme.colorScheme.primary else Color(0xFFBDBDBD),
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
        )
    }
}

@Composable
private fun ModeSwitch(
    mode: CaptureMode,
    enabled: Boolean,
    onMode: (CaptureMode) -> Unit,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Row(
            modifier = Modifier.background(Color(0x33FFFFFF), RoundedCornerShape(16.dp)),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ModeChip(
                selected = mode == CaptureMode.PHOTO,
                enabled = enabled,
                icon = Icons.Default.PhotoCamera,
                label = "Foto",
            ) { onMode(CaptureMode.PHOTO) }
            ModeChip(
                selected = mode == CaptureMode.VIDEO,
                enabled = enabled,
                icon = Icons.Default.Videocam,
                label = "Video",
            ) { onMode(CaptureMode.VIDEO) }
        }
    }
}

@Composable
private fun ModeChip(
    selected: Boolean,
    enabled: Boolean,
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    TextButton(
        onClick = onClick,
        enabled = enabled,
        colors = ButtonDefaults.textButtonColors(
            contentColor = if (selected) Color.Black else Color.White,
            disabledContentColor = Color(0x66FFFFFF),
            disabledContainerColor = Color.Transparent,
        ),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
        modifier = if (selected) {
            Modifier.background(MaterialTheme.colorScheme.primary, RoundedCornerShape(16.dp))
        } else {
            Modifier
        },
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(3.dp))
        Text(label, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun ShutterButton(
    mode: CaptureMode,
    isRecording: Boolean,
    isCapturing: Boolean,
    supported: Boolean,
    countdown: Int,
    onClick: () -> Unit,
) {
    val isVideo = mode == CaptureMode.VIDEO
    val innerColor = when {
        isVideo && isRecording -> Color(0xFFE53935)
        isCapturing || countdown > 0 -> Color(0xFF9E9E9E)
        else -> Color.White
    }
    Button(
        onClick = onClick,
        // Tetap aktif saat hitung mundur agar bisa dibatalkan, tapi mati saat
        // rekaman sedang distart/dihentikan atau mode video tak didukung.
        enabled = !isCapturing && supported,
        shape = CircleShape,
        contentPadding = PaddingValues(0.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = Color(0x33FFFFFF),
            contentColor = innerColor,
            disabledContainerColor = Color(0x22FFFFFF),
            disabledContentColor = innerColor,
        ),
        modifier = Modifier.size(68.dp),
    ) {
        Box(
            modifier = Modifier
                .size(if (isVideo && isRecording) 26.dp else 52.dp)
                .background(
                    color = innerColor,
                    shape = if (isVideo) RoundedCornerShape(8.dp) else CircleShape,
                ),
        )
    }
}

private fun timerIcon(seconds: Int): ImageVector =
    if (seconds > 0) Icons.Default.Timer else Icons.Default.CenterFocusStrong

private fun timerLabel(seconds: Int): String = when (seconds) {
    0 -> "Timer"
    else -> "${seconds}s"
}
