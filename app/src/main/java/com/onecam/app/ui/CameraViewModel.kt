package com.onecam.app.ui

import android.app.Application
import android.net.Uri
import android.view.Surface
import androidx.camera.video.Quality
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.viewModelScope
import com.onecam.app.camera.AspectOption
import com.onecam.app.camera.CameraCapabilityRepository
import com.onecam.app.camera.CameraEngine
import com.onecam.app.camera.CaptureMode
import com.onecam.app.camera.FlashMode
import com.onecam.app.camera.HdrSupport
import com.onecam.app.camera.LensInfo
import com.onecam.app.camera.TapResult
import com.onecam.app.camera.VideoQualityOption
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Satu chip zoom di atas preview (0.6x, 1x, ...). */
data class ZoomChip(
    val lensIndex: Int,
    val label: String,
    val zoomRatio: Float,
)

/** Titik fokus yang sedang dianimasikan, dalam koordinat view. */
data class FocusIndicator(
    val id: Long,
    val x: Float,
    val y: Float,
    val focused: Boolean,
)

data class CameraUiState(
    val isLoading: Boolean = true,
    val lenses: List<LensInfo> = emptyList(),
    val selectedLensIndex: Int = 0,
    val zoomChips: List<ZoomChip> = emptyList(),
    val mode: CaptureMode = CaptureMode.PHOTO,
    val aspect: AspectOption = AspectOption.RATIO_4_3,
    val flashMode: FlashMode = FlashMode.OFF,
    val screenFlashEnabled: Boolean = true,
    val hdrSupported: HdrSupport = HdrSupport.NONE,
    val hdrEnabled: Boolean = false,
    val timerSeconds: Int = 0,
    val countdown: Int = 0,
    val focus: FocusIndicator? = null,
    val zoomRatio: Float = 1f,
    val minZoom: Float = 1f,
    val maxZoom: Float = 1f,
    val photoSizeLabel: String? = null,
    val rotation: Int = Surface.ROTATION_0,
    val isRecording: Boolean = false,
    val isCapturing: Boolean = false,
    /** true selama bind ulang berjalan (ganti lensa/mode/resolusi/FPS). */
    val isBinding: Boolean = false,
    val lastSavedUri: Uri? = null,
    val message: String? = null,
    val error: String? = null,
    /** Pilihan resolusi video ≤ FHD yang didukung lensa aktif. */
    val videoQualities: List<VideoQualityOption> = emptyList(),
    /** Pilihan FPS (15/30) yang didukung rentang AE lensa aktif. */
    val videoFpsOptions: List<Int> = emptyList(),
    val videoQuality: VideoQualityOption? = null,
    val videoFps: Int? = null,
    /** Durasi rekaman berjalan, dalam milidetik. */
    val recordingMillis: Long = 0L,
) {
    val selectedLens: LensInfo?
        get() = lenses.getOrNull(selectedLensIndex)

    val isFront: Boolean
        get() = selectedLens?.isFront == true

    val canShowHdr: Boolean
        get() = hdrSupported != HdrSupport.NONE

    val canShowFlash: Boolean
        get() = selectedLens?.capabilities?.hasFlash == true

    val canShowScreenFlash: Boolean
        get() = selectedLens?.isFront == true

    /** Indeks lensa depan pertama (bila ada) untuk tombol ganti kamera. */
    val frontLensIndex: Int?
        get() = lenses.indexOfFirst { it.isFront }.takeIf { it >= 0 }

    /** Indeks lensa belakang utama (dipakai saat kembali dari kamera depan). */
    val backMainLensIndex: Int?
        get() = zoomChips.firstOrNull { it.zoomRatio >= 0.999f }?.lensIndex
            ?: lenses.indexOfFirst { !it.isFront }.takeIf { it >= 0 }

    /** Lensa aktif benar-benar bisa merekam (ada kualitas terpasang). */
    val canRecord: Boolean
        get() = videoQuality != null

    val recordingLabel: String
        get() {
            val totalSeconds = (recordingMillis / 1000L).coerceAtLeast(0L)
            val hours = totalSeconds / 3600L
            val minutes = (totalSeconds % 3600L) / 60L
            val seconds = totalSeconds % 60L
            return if (hours > 0L) {
                String.format(java.util.Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
            } else {
                String.format(java.util.Locale.US, "%02d:%02d", minutes, seconds)
            }
        }
}

class CameraViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = CameraCapabilityRepository(application)
    private val engine = CameraEngine(application, repository)

    private val _state = MutableStateFlow(CameraUiState())
    val state: StateFlow<CameraUiState> = _state.asStateFlow()

    private var previewView: PreviewView? = null
    private var lifecycleOwner: LifecycleOwner? = null
    private var countdownJob: Job? = null
    private var bindJob: Job? = null
    private var recordingJob: Job? = null
    private var recordingToken = 0
    private var focusId = 0L

    init {
        engine.onZoomState = { zoomState ->
            _state.value = _state.value.copy(
                zoomRatio = zoomState.zoomRatio,
                minZoom = zoomState.minZoomRatio,
                maxZoom = zoomState.maxZoomRatio,
            )
        }
        engine.onError = { message ->
            _state.value = _state.value.copy(error = message)
        }
        viewModelScope.launch {
            val lenses = repository.loadLenses()
            val chips = buildZoomChips(lenses)
            val initialIndex = chips.firstOrNull()?.lensIndex ?: 0
            _state.value = _state.value.copy(
                isLoading = false,
                lenses = lenses,
                zoomChips = chips,
                selectedLensIndex = initialIndex,
                error = if (lenses.isEmpty()) "Tidak ada kamera yang bisa dipakai" else null,
            )
            // attachPreview bisa selesai lebih dulu dari pemuatan lensa:
            // bind susulan ini memastikan kamera tetap terpasang.
            if (previewView != null && lifecycleOwner != null) {
                requestBind()
            }
        }
    }

    /**
     * Menghubungkan overlay screen flash Compose ke engine. [apply] harus
     * menampilkan overlay lalu memanggil callback selesai; [clear] menyembunyikan.
     */
    fun bindScreenFlash(
        apply: (Long, () -> Unit) -> Unit,
        clear: () -> Unit,
    ) {
        engine.screenFlash.onApply = apply
        engine.screenFlash.onClear = clear
    }

    fun attachPreview(view: PreviewView, owner: LifecycleOwner) {
        previewView = view
        lifecycleOwner = owner
        viewModelScope.launch {
            val result = engine.initialize()
            if (result.isFailure) {
                _state.value = _state.value.copy(error = "CameraX gagal inisialisasi")
                return@launch
            }
            requestBind()
        }
    }

    fun detachPreview() {
        cancelCountdown()
        stopRecordingTicker()
        bindJob?.cancel()
        bindJob = null
        engine.screenFlash.onApply = null
        engine.screenFlash.onClear = null
        engine.unbind()
        previewView = null
        lifecycleOwner = null
        // engine.unbind() menghentikan rekaman; state harus ikut bersih agar
        // saat preview dipasang lagi tombol tidak terkunci di posisi stop.
        if (_state.value.isRecording || _state.value.isCapturing) {
            _state.value = _state.value.copy(
                isRecording = false,
                isCapturing = false,
                recordingMillis = 0L,
            )
        }
    }

    /** Dipanggil saat rotasi layar berubah tanpa recreate Activity. */
    fun onRotationChanged(rotation: Int) {
        if (rotation == _state.value.rotation) return
        _state.value = _state.value.copy(rotation = rotation)
        engine.updateRotation(rotation)
    }

    fun selectLens(index: Int) {
        if (index == _state.value.selectedLensIndex) return
        if (index !in _state.value.lenses.indices) return
        if (_state.value.isRecording || _state.value.isCapturing) {
            _state.value = _state.value.copy(message = "Hentikan rekaman dulu")
            return
        }
        cancelCountdown()
        _state.value = _state.value.copy(selectedLensIndex = index, focus = null)
        requestBind()
    }

    fun setMode(mode: CaptureMode) {
        if (mode == _state.value.mode) return
        if (_state.value.isRecording || _state.value.isCapturing) {
            _state.value = _state.value.copy(message = "Hentikan rekaman dulu")
            return
        }
        cancelCountdown()
        _state.value = _state.value.copy(mode = mode)
        requestBind()
    }

    /** Tukar kamera belakang <-> depan. */
    fun toggleFrontCamera() {
        val current = _state.value
        if (current.isRecording || current.isCapturing) {
            _state.value = current.copy(message = "Hentikan rekaman dulu")
            return
        }
        val frontIndex = current.frontLensIndex
        val target = if (current.isFront) {
            current.backMainLensIndex ?: return
        } else {
            frontIndex ?: run {
                _state.value = current.copy(message = "Kamera depan tidak tersedia")
                return
            }
        }
        selectLens(target)
    }

    fun setAspect(aspect: AspectOption) {
        if (aspect == _state.value.aspect) return
        if (_state.value.isRecording || _state.value.isCapturing) {
            _state.value = _state.value.copy(message = "Hentikan rekaman dulu")
            return
        }
        cancelCountdown()
        _state.value = _state.value.copy(aspect = aspect)
        requestBind()
    }

    fun cycleFlash() {
        val lens = _state.value.selectedLens ?: return
        if (lens.isFront) {
            // Kamera depan tidak punya lampu: tombol memakai screen flash.
            val next = !_state.value.screenFlashEnabled
            _state.value = _state.value.copy(screenFlashEnabled = next)
            engine.setScreenFlashEnabled(next)
            return
        }
        if (!lens.capabilities.hasFlash) {
            _state.value = _state.value.copy(message = "Kamera ini tanpa flash")
            return
        }
        val next = when (_state.value.flashMode) {
            FlashMode.OFF -> FlashMode.AUTO
            FlashMode.AUTO -> FlashMode.ON
            FlashMode.ON -> FlashMode.OFF
        }
        _state.value = _state.value.copy(flashMode = next)
        engine.setFlashMode(next)
    }

    fun toggleHdr() {
        val current = _state.value
        if (current.hdrSupported == HdrSupport.NONE) return
        if (current.isRecording) {
            _state.value = current.copy(message = "HDR hanya untuk foto")
            return
        }
        _state.value = current.copy(hdrEnabled = !current.hdrEnabled)
        requestBind()
    }

    fun cycleTimer() {
        val next = when (_state.value.timerSeconds) {
            0 -> 3
            3 -> 10
            else -> 0
        }
        if (next != 0 && _state.value.isRecording) {
            _state.value = _state.value.copy(message = "Timer hanya untuk foto")
            return
        }
        _state.value = _state.value.copy(timerSeconds = next, countdown = 0)
    }

    fun setZoom(linear: Float) {
        engine.setZoom(linear)
    }

    fun zoomBy(factor: Float) {
        engine.zoomBy(factor)
    }

    /** Ketuk preview: AF+AE di lensa ber-AF, AE saja di lensa fixed-focus. */
    fun tapToFocus(x: Float, y: Float) {
        val lens = _state.value.selectedLens ?: return
        val hasAf = lens.capabilities.supportsAutoFocus
        focusId += 1
        val indicator = FocusIndicator(focusId, x, y, focused = false)
        _state.value = _state.value.copy(focus = indicator)

        viewModelScope.launch {
            when (engine.focusAt(x, y)) {
                TapResult.FOCUSED -> {
                    updateFocus(indicator.id, focused = true)
                    _state.value = _state.value.copy(message = "Fokus terkunci")
                }
                TapResult.FOCUS_FAILED -> {
                    updateFocus(indicator.id, focused = false)
                    _state.value = _state.value.copy(message = "Fokus gagal, coba lagi")
                }
                TapResult.METERED -> {
                    updateFocus(indicator.id, focused = true)
                    _state.value = _state.value.copy(
                        message = if (hasAf) "Eksposur diukur" else "Eksposur diukur (fokus tetap)",
                    )
                }
                TapResult.UNSUPPORTED -> {
                    _state.value = _state.value.copy(focus = null)
                }
            }
        }
    }

    private fun updateFocus(id: Long, focused: Boolean) {
        val current = _state.value.focus ?: return
        if (current.id != id) return
        _state.value = _state.value.copy(focus = current.copy(focused = focused))
    }

    /** Satu bind pada satu waktu; permintaan terbaru menang. */
    private fun requestBind() {
        bindJob?.cancel()
        _state.value = _state.value.copy(isBinding = true)
        bindJob = viewModelScope.launch { bindCurrent() }
    }

    private suspend fun bindCurrent() {
        val view = previewView
        val owner = lifecycleOwner
        val current = _state.value
        val lens = current.selectedLens
        if (view == null || owner == null || lens == null) {
            // Tidak ada yang bisa di-bind; jangan tinggalkan flag menyala.
            _state.value = _state.value.copy(isBinding = false)
            return
        }

        val result = engine.bind(
            lifecycleOwner = owner,
            view = view,
            request = CameraEngine.BindRequest(
                lens = lens,
                mode = current.mode,
                flashMode = current.flashMode,
                screenFlash = current.screenFlashEnabled,
                hdrEnabled = current.hdrEnabled,
                aspect = current.aspect,
                rotation = current.rotation,
                videoQuality = current.videoQuality?.quality,
                videoFps = current.videoFps,
            ),
        )

        _state.value = if (result.isSuccess) {
            val zoom = engine.currentZoomState()
            val bound = result.getOrNull()
            val label = bound?.photoSize?.let { "${it.width}x${it.height}" }
            val hdrSupported = bound?.hdrSupport ?: HdrSupport.NONE
            val appliedQuality = bound?.videoQuality
            val appliedFps = bound?.videoFps
            val requestedQuality = current.videoQuality
            val adjusted = when {
                current.mode != CaptureMode.VIDEO -> null
                current.videoFps != null && appliedFps == null ->
                    "Kombinasi resolusi/FPS ditolak device, FPS jadi otomatis"
                current.videoFps != null && appliedFps != null &&
                    appliedFps != current.videoFps ->
                    "FPS disesuaikan ke ${appliedFps}fps"
                requestedQuality != null && appliedQuality != null &&
                    appliedQuality.quality != requestedQuality.quality ->
                    "Resolusi disesuaikan ke ${appliedQuality.label}"
                else -> null
            }
            _state.value.copy(
                zoomRatio = zoom?.zoomRatio ?: 1f,
                minZoom = zoom?.minZoomRatio ?: 1f,
                maxZoom = zoom?.maxZoomRatio ?: 1f,
                hdrSupported = hdrSupported,
                hdrEnabled = bound?.hdrApplied ?: false,
                photoSizeLabel = label,
                // Preferensi video hanya ditimpa saat memang bind video;
                // bind foto tidak membawa info ini dan tidak boleh mereset.
                videoQualities = if (current.mode == CaptureMode.VIDEO) {
                    bound?.videoQualities ?: emptyList()
                } else {
                    _state.value.videoQualities
                },
                videoFpsOptions = if (current.mode == CaptureMode.VIDEO) {
                    bound?.videoFpsOptions ?: emptyList()
                } else {
                    _state.value.videoFpsOptions
                },
                videoQuality = if (current.mode == CaptureMode.VIDEO) {
                    appliedQuality
                } else {
                    _state.value.videoQuality
                },
                videoFps = if (current.mode == CaptureMode.VIDEO) {
                    appliedFps
                } else {
                    _state.value.videoFps
                },
                message = adjusted ?: _state.value.message,
                error = null,
                isBinding = false,
            )
        } else {
            _state.value.copy(
                error = result.exceptionOrNull()?.message ?: "Gagal membuka kamera",
                isBinding = false,
            )
        }
    }

    /** Ganti resolusi video; rekaman berjalan harus dihentikan dulu. */
    fun setVideoQuality(quality: Quality) {
        val current = _state.value
        if (current.mode != CaptureMode.VIDEO) return
        if (current.isRecording) {
            _state.value = current.copy(message = "Hentikan rekaman dulu")
            return
        }
        if (current.videoQualities.none { it.quality == quality }) return
        if (current.videoQuality?.quality == quality) return
        val option = current.videoQualities.first { it.quality == quality }
        _state.value = current.copy(videoQuality = option, isBinding = true)
        requestBind()
    }

    /** Ganti FPS 15 <-> 30 sesuai dukungan rentang AE device. */
    fun setVideoFps(fps: Int) {
        val current = _state.value
        if (current.mode != CaptureMode.VIDEO) return
        if (current.isRecording) {
            _state.value = current.copy(message = "Hentikan rekaman dulu")
            return
        }
        if (fps !in current.videoFpsOptions) return
        if (current.videoFps == fps) return
        _state.value = current.copy(videoFps = fps, isBinding = true)
        requestBind()
    }

    fun capturePhoto() {
        val current = _state.value
        if (current.isCapturing || current.countdown > 0) return
        if (current.mode != CaptureMode.PHOTO) return

        if (current.timerSeconds > 0) {
            startCountdown(current.timerSeconds)
        } else {
            fireCapture()
        }
    }

    private fun startCountdown(seconds: Int) {
        cancelCountdown()
        _state.value = _state.value.copy(countdown = seconds, message = null)
        countdownJob = viewModelScope.launch {
            var remaining = seconds
            while (remaining > 0) {
                _state.value = _state.value.copy(countdown = remaining)
                delay(1000)
                remaining -= 1
            }
            _state.value = _state.value.copy(countdown = 0)
            fireCapture()
        }
    }

    fun cancelCountdown() {
        countdownJob?.cancel()
        countdownJob = null
        if (_state.value.countdown != 0) {
            _state.value = _state.value.copy(countdown = 0)
        }
    }

    private fun fireCapture() {
        if (_state.value.isCapturing) return
        _state.value = _state.value.copy(isCapturing = true, message = null)
        engine.takePhoto(
            onSaved = { uri ->
                _state.value = _state.value.copy(
                    isCapturing = false,
                    lastSavedUri = uri,
                    message = "Foto tersimpan di Pictures/OneCam",
                )
            },
            onFailure = { message ->
                _state.value = _state.value.copy(isCapturing = false, error = message)
            },
        )
    }

    fun toggleRecording(withAudio: Boolean) {
        if (_state.value.mode != CaptureMode.VIDEO) return

        if (_state.value.videoQuality == null) {
            _state.value = _state.value.copy(
                message = "Lensa ini tidak mendukung rekaman video",
            )
            return
        }

        if (_state.value.isRecording) {
            // Status isRecording baru turun saat Finalize tiba. Ketukan ganda
            // saat menunggu Finalize diamankan di engine (stopRequested).
            engine.stopRecording()
            return
        }
        if (_state.value.isCapturing) return

        _state.value = _state.value.copy(isCapturing = true, message = null)
        val result = engine.startRecording(withAudio = withAudio) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    // Rekaman benar-benar mulai: watchdog tidak relevan lagi.
                    recordingToken += 1
                    _state.value = _state.value.copy(
                        isCapturing = false,
                        isRecording = true,
                        recordingMillis = 0L,
                        message = null,
                    )
                    startRecordingTicker()
                }
                is VideoRecordEvent.Finalize -> {
                    recordingToken += 1
                    stopRecordingTicker()
                    val uri = event.outputResults.outputUri
                    _state.value = if (event.hasError()) {
                        // File tanpa data valid bukan kegagalan penyimpanan;
                        // beri pesan yang bisa ditindaklanjuti.
                        val reason = when (event.error) {
                            VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA ->
                                "Rekaman terlalu pendek"
                            VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE ->
                                "Penyimpanan penuh"
                            else -> "Rekaman gagal (kode ${event.error})"
                        }
                        _state.value.copy(
                            isRecording = false,
                            isCapturing = false,
                            recordingMillis = 0L,
                            error = reason,
                        )
                    } else {
                        _state.value.copy(
                            isRecording = false,
                            isCapturing = false,
                            recordingMillis = 0L,
                            lastSavedUri = uri,
                            message = "Video tersimpan di Movies/OneCam",
                        )
                    }
                }
                else -> Unit
            }
        }
        if (result.isFailure) {
            stopRecordingTicker()
            _state.value = _state.value.copy(
                isRecording = false,
                isCapturing = false,
                recordingMillis = 0L,
                error = result.exceptionOrNull()?.message ?: "Gagal memulai rekaman",
            )
        } else {
            // Jaring aman: bila event Start tidak pernah tiba (mis. sesi
            // kamera terganggu), tombol tidak boleh terkunci selamanya.
            // Token memastikan watchdog rekaman lama tidak mematikan rekaman
            // baru yang sedang menunggu Start.
            val token = ++recordingToken
            viewModelScope.launch {
                delay(5000)
                if (token != recordingToken) return@launch
                if (!_state.value.isRecording && _state.value.isCapturing) {
                    _state.value = _state.value.copy(
                        isCapturing = false,
                        error = "Rekaman tidak pernah mulai",
                    )
                    engine.stopRecording()
                }
            }
        }
    }

    /**
     * Detik berjalan dihitung lokal dari jam dinding. Status event CameraX
     * tidak datang setiap detik, jadi indikator tidak boleh bergantung padanya.
     */
    private fun startRecordingTicker() {
        stopRecordingTicker()
        val startedAt = System.currentTimeMillis()
        recordingJob = viewModelScope.launch {
            while (true) {
                _state.value = _state.value.copy(
                    recordingMillis = System.currentTimeMillis() - startedAt,
                )
                delay(500)
            }
        }
    }

    private fun stopRecordingTicker() {
        recordingJob?.cancel()
        recordingJob = null
    }

    fun consumeMessage() {
        _state.value = _state.value.copy(message = null)
    }

    fun consumeError() {
        _state.value = _state.value.copy(error = null)
    }

    fun clearFocus() {
        _state.value = _state.value.copy(focus = null)
    }

    override fun onCleared() {
        cancelCountdown()
        stopRecordingTicker()
        engine.unbind()
        super.onCleared()
    }

    /**
     * Chip zoom diturunkan dari resolusi JPEG + FOV horizontal, bukan ID
     * kamera hardcoded. Lensa belakang beresolusi penuh diurutkan; lensa
     * dengan area JPEG terbesar menjadi acuan 1x, lensa yang lebih lebar
     * menjadi chip <1x (mis. ultrawide). Lensa 2MP/makro tersaring oleh
     * syarat lebar JPEG (>= 3000 px).
     */
    private fun buildZoomChips(lenses: List<LensInfo>): List<ZoomChip> {
        val backHighRes = lenses.mapIndexedNotNull { index, lens ->
            if (lens.isFront) null else index to lens
        }.filter { (_, lens) ->
            lens.capabilities.jpegWidth >= 3000 && lens.capabilities.jpegHeight > 0
        }

        if (backHighRes.isEmpty()) return emptyList()

        val main = backHighRes.maxByOrNull { (_, lens) ->
            lens.capabilities.jpegWidth.toLong() * lens.capabilities.jpegHeight
        } ?: return emptyList()

        if (main.second.capabilities.sensorWidthMm <= 0f) {
            // Tanpa info sensor, chip tunggal 1x pada lensa utama.
            return listOf(ZoomChip(main.first, formatZoom(1f), 1f))
        }

        val wider = backHighRes
            .filter { (index, lens) ->
                index != main.first && lens.capabilities.sensorWidthMm > 0f &&
                    lens.framingRatioTo(main.second) < 0.98f
            }
            .sortedBy { (_, lens) -> lens.framingRatioTo(main.second) }

        val chips = mutableListOf<ZoomChip>()
        wider.forEach { (index, lens) ->
            val ratio = lens.framingRatioTo(main.second)
            chips += ZoomChip(index, formatZoom(ratio), ratio)
        }
        chips += ZoomChip(main.first, formatZoom(1f), 1f)
        return chips
    }

    private fun formatZoom(ratio: Float): String {
        val rounded = (ratio * 10f).roundToInt() / 10f
        val text = if (rounded % 1f == 0f) {
            rounded.toInt().toString()
        } else {
            String.format(java.util.Locale.US, "%.1f", rounded)
        }
        return "${text}x"
    }
}
