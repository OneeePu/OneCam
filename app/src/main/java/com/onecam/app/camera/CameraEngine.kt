package com.onecam.app.camera

import android.content.ContentValues
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.RggbChannelVector
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.ZoomState
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import com.google.common.util.concurrent.ListenableFuture
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine

/** Hasil satu ketukan pada preview. */
enum class TapResult { FOCUSED, METERED, FOCUS_FAILED, UNSUPPORTED }

/**
 * Screen flash untuk kamera depan.
 *
 * [ImageCapture.FLASH_MODE_SCREEN] mewajibkan sebuah [ImageCapture.ScreenFlash].
 * Implementasi ini meneruskan permintaan ke UI Compose lewat [onApply]; UI
 * menampilkan overlay putih lalu memanggil callback selesai, sehingga capture
 * dijalankan saat layar benar-benar putih.
 */
class OneCamScreenFlash : ImageCapture.ScreenFlash {

    /** (durasiMillis, selesai) -> tampilkan overlay lalu panggil selesai. */
    var onApply: ((Long, () -> Unit) -> Unit)? = null
    var onClear: (() -> Unit)? = null

    override fun apply(durationMillis: Long, listener: ImageCapture.ScreenFlashListener) {
        val handler = onApply
        if (handler == null) {
            // Tanpa UI, jangan biarkan capture menunggu sampai timeout 3 detik.
            listener.onCompleted()
        } else {
            handler(durationMillis) { listener.onCompleted() }
        }
    }

    override fun clear() {
        onClear?.invoke()
    }
}

/**
 * Pembungkus CameraX + Camera2 Interop untuk Photo Mode dan Video.
 *
 * Semua resolusi dihitung dari StreamConfigurationMap device, lensa dipilih
 * lewat LENS_FACING + focal length (tidak ada ID hardcoded), dan setiap fitur
 * punya jalur fallback bila tidak didukung.
 */
@OptIn(ExperimentalCamera2Interop::class)
class CameraEngine(
    private val context: Context,
    private val repository: CameraCapabilityRepository,
) {

    /** Overlay screen flash untuk kamera depan; dihubungkan oleh UI Compose. */
    val screenFlash = OneCamScreenFlash()

    private val mainExecutor: Executor = ContextCompat.getMainExecutor(context)

    private var provider: ProcessCameraProvider? = null
    private var extensionsManager: ExtensionsManager? = null

    private var camera: Camera? = null
    private var preview: Preview? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var videoFile: File? = null
    private var stopRequested = false

    private var previewView: PreviewView? = null
    private var boundLens: LensInfo? = null

    /**
     * Kontrol Pro butuh akses ke Camera2CameraControl milik sesi aktif.
     * Cache per-bind; diisi di [bindUseCases] dan dibersihkan di
     * [resetBoundRefs] agar tidak pernah memakai kontrol sesi lama.
     */
    private var camera2Control: Camera2CameraControl? = null
    private var proCaps: ProModeCaps? = null
    private var currentPro: ProSettings? = null
    private val proApplyMutex = Mutex()

    // Nilai terakhir dari TotalCaptureResult; ditulis dari thread kamera.
    @Volatile private var lastSensitivity: Int? = null
    @Volatile private var lastExposureNs: Long? = null
    @Volatile private var lastFocusDioptre: Float? = null
    @Volatile private var lastFrameDurationNs: Long? = null
    @Volatile private var autoGains: RggbChannelVector? = null
    @Volatile private var autoTransform: ColorSpaceTransform? = null

    /**
     * Callback sesi untuk menyimpan ACK sensor + hasil white balance otomatis.
     * Gain/transform hanya diperbarui saat AWB masih otomatis supaya nilai
     * Kelvin tidak memakai hasil koreksi manualnya sendiri sebagai acuan.
     */
    private val resultCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { lastSensitivity = it }
            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { lastExposureNs = it }
            result.get(CaptureResult.SENSOR_FRAME_DURATION)?.let { lastFrameDurationNs = it }
            result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { lastFocusDioptre = it }
            val pro = currentPro
            val awbAuto = pro == null || (!pro.kelvinManual &&
                pro.awbMode == CameraMetadata.CONTROL_AWB_MODE_AUTO)
            if (awbAuto) {
                result.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { autoGains = it }
                result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let {
                    autoTransform = it
                }
            }
        }
    }

    private val zoomObserver = Observer<ZoomState> { state -> onZoomState?.invoke(state) }

    var onZoomState: ((ZoomState) -> Unit)? = null
    var onError: ((String) -> Unit)? = null

    data class BindRequest(
        val lens: LensInfo,
        val mode: CaptureMode,
        val flashMode: FlashMode,
        val screenFlash: Boolean,
        val hdrEnabled: Boolean,
        val aspect: AspectOption,
        val rotation: Int,
        /** Resolusi video yang diminta UI; null = otomatis (tertinggi ≤ FHD). */
        val videoQuality: Quality? = null,
        /** FPS yang diminta UI; null = otomatis (30 lalu 15). */
        val videoFps: Int? = null,
    )

    data class BindResult(
        val hdrSupport: HdrSupport,
        /** true hanya bila HDR benar-benar aktif pada bind yang berhasil. */
        val hdrApplied: Boolean,
        val photoSize: Size?,
        /** Pilihan resolusi video yang benar-benar didukung kamera ini. */
        val videoQualities: List<VideoQualityOption> = emptyList(),
        /** Pilihan FPS 15/30 yang didukung rentang AE kamera ini. */
        val videoFpsOptions: List<Int> = emptyList(),
        /** Resolusi video yang terpasang pada recorder. */
        val videoQuality: VideoQualityOption? = null,
        /** FPS yang dipasang lewat Camera2Interop. */
        val videoFps: Int? = null,
    )

    /** Pilihan video hasil pembacaan [VideoOptions]. */
    private data class VideoSetup(
        val qualities: List<VideoQualityOption>,
        val fpsOptions: List<Int>,
        val quality: VideoQualityOption?,
        val fps: Int?,
        val fpsRange: Range<Int>?,
    )

    /** Cara memilih resolusi foto: ukuran terverifikasi, terbesar per rasio, atau default CameraX. */
    private enum class PhotoResolution { CAPPED, LARGEST_FOR_ASPECT, DEFAULT }

    private data class Attempt(
        val selector: CameraSelector,
        val photoMode: PhotoResolution,
        val photoSize: Size?,
        val hdrSceneMode: Boolean,
        /** HDR benar-benar diminta pada percobaan ini. */
        val hdrApplied: Boolean,
    )

    suspend fun initialize(): Result<Unit> = runCatching {
        val cameraProvider = provider ?: awaitFuture(
            ProcessCameraProvider.getInstance(context)
        ).also { provider = it }

        if (extensionsManager == null) {
            extensionsManager = runCatching {
                awaitFuture(ExtensionsManager.getInstanceAsync(context, cameraProvider))
            }.onFailure {
                // Ekstensi vendor memang opsional; ketiadaannya bukan error.
                Log.i(TAG, "CameraX Extensions tidak tersedia: ${it.message}")
            }.getOrNull()
        }
    }

    suspend fun bind(
        lifecycleOwner: LifecycleOwner,
        view: PreviewView,
        request: BindRequest,
    ): Result<BindResult> {
        val cameraProvider = provider
            ?: return Result.failure(IllegalStateException("Camera provider belum siap"))

        previewView = view
        val lens = request.lens
        val baseSelector = lensSelector(lens)
        val rotation = view.display?.rotation ?: request.rotation

        // 1) Coba ekstensi HDR CameraX (paling ideal, ditangani vendor).
        val extensionAvailable = extensionsManager?.let { manager ->
            runCatching {
                manager.isExtensionAvailable(baseSelector, ExtensionMode.HDR)
            }.getOrDefault(false)
        } ?: false

        // 2) Fallback Camera2 scene mode, hanya bila scene 18 ada di device.
        val hdrSupport = when {
            extensionAvailable -> HdrSupport.EXTENSION
            lens.capabilities.supportsHdrSceneMode -> HdrSupport.SCENE_MODE
            else -> HdrSupport.NONE
        }

        val useExtension = hdrSupport == HdrSupport.EXTENSION &&
            request.hdrEnabled &&
            request.mode == CaptureMode.PHOTO

        val selector = if (useExtension) {
            runCatching {
                extensionsManager!!.getExtensionEnabledCameraSelector(
                    baseSelector,
                    ExtensionMode.HDR,
                )
            }.getOrDefault(baseSelector)
        } else {
            baseSelector
        }

        val photoSize = pickPhotoSize(lens, request.aspect)
        val sceneHdr = hdrSupport == HdrSupport.SCENE_MODE &&
            request.hdrEnabled &&
            request.mode == CaptureMode.PHOTO

        // Dukungan rekaman dibaca dari CameraInfo kamera yang akan di-bind,
        // bukan dari ID hardcoded.
        val videoSetup = if (request.mode == CaptureMode.VIDEO) {
            resolveVideoSetup(cameraProvider, lens, request)
        } else {
            null
        }

        // Mode video tidak memakai ImageCapture, jadi varian resolusi foto
        // tidak relevan. Fallback: FPS dilepas dulu, lalu kualitas diturunkan
        // satu per satu, karena kombinasi FPS + resolusi bisa ditolak encoder.
        if (request.mode == CaptureMode.VIDEO) {
            val attempts = buildList {
                videoSetup?.let { setup ->
                    add(setup)
                    if (setup.fpsRange != null) {
                        // FPS dilepas dulu: paling sering jadi penyebab encoder
                        // menolak kombinasi pada resolusi tinggi.
                        add(setup.copy(fpsRange = null))
                    }
                    setup.qualities.drop(1).forEach { option ->
                        add(setup.copy(quality = option, fpsRange = null))
                    }
                }
            }.distinctBy { it.quality?.quality to it.fpsRange }

            // Lensa tanpa kualitas rekaman yang didukung: tetap pasang preview
            // supaya UI tidak mati, dan laporkan daftar kosong agar tombol
            // rekam dinonaktifkan.
            if (attempts.isEmpty()) {
                return try {
                    cameraProvider.unbindAll()
                    resetBoundRefs()
                    bindUseCases(
                        cameraProvider = cameraProvider,
                        lifecycleOwner = lifecycleOwner,
                        view = view,
                        selector = baseSelector,
                        request = request,
                        rotation = rotation,
                        attempt = Attempt(
                            selector = baseSelector,
                            photoMode = PhotoResolution.DEFAULT,
                            photoSize = null,
                            hdrSceneMode = false,
                            hdrApplied = false,
                        ),
                        video = null,
                    )
                    Result.success(
                        BindResult(
                            hdrSupport = HdrSupport.NONE,
                            hdrApplied = false,
                            photoSize = null,
                            videoQualities = emptyList(),
                            videoFpsOptions = videoSetup?.fpsOptions ?: emptyList(),
                            videoQuality = null,
                            videoFps = videoSetup?.fps,
                        )
                    )
                } catch (t: Throwable) {
                    Log.w(TAG, "Bind preview-only gagal", t)
                    onError?.invoke(t.message ?: "Kamera gagal dibuka")
                    Result.failure(t)
                }
            }

            var lastError: Throwable? = null
            for ((index, setup) in attempts.withIndex()) {
                try {
                    cameraProvider.unbindAll()
                    resetBoundRefs()
                    bindUseCases(
                        cameraProvider = cameraProvider,
                        lifecycleOwner = lifecycleOwner,
                        view = view,
                        selector = baseSelector,
                        request = request,
                        rotation = rotation,
                        attempt = Attempt(
                            selector = baseSelector,
                            photoMode = PhotoResolution.DEFAULT,
                            photoSize = null,
                            hdrSceneMode = false,
                            hdrApplied = false,
                        ),
                        video = setup,
                    )
                    return Result.success(
                        BindResult(
                            hdrSupport = HdrSupport.NONE,
                            hdrApplied = false,
                            photoSize = null,
                            videoQualities = setup.qualities,
                            videoFpsOptions = setup.fpsOptions,
                            videoQuality = setup.quality,
                            // null berarti FPS eksplisit tidak terpasang
                            // (percobaan fallback), bukan "0 fps".
                            videoFps = setup.fpsRange?.let { setup.fps },
                        )
                    )
                } catch (t: Throwable) {
                    lastError = t
                    Log.w(TAG, "Bind video percobaan ${index + 1} gagal", t)
                }
            }

            val message = lastError?.message ?: "Kamera video gagal dibuka"
            onError?.invoke(message)
            return Result.failure(lastError ?: IllegalStateException(message))
        }

        // Urutan fallback: ukuran terverifikasi -> terbesar per rasio -> default CameraX.
        val attempts = buildList {
            if (photoSize != null) {
                add(
                    Attempt(
                        selector = selector,
                        photoMode = PhotoResolution.CAPPED,
                        photoSize = photoSize,
                        hdrSceneMode = sceneHdr,
                        hdrApplied = useExtension || sceneHdr,
                    )
                )
            }
            add(
                Attempt(
                    selector = selector,
                    photoMode = PhotoResolution.LARGEST_FOR_ASPECT,
                    photoSize = null,
                    hdrSceneMode = sceneHdr,
                    hdrApplied = useExtension || sceneHdr,
                )
            )
            add(
                Attempt(
                    selector = selector,
                    photoMode = PhotoResolution.DEFAULT,
                    photoSize = null,
                    hdrSceneMode = false,
                    // Selector ekstensi tetap mengaktifkan HDR vendor.
                    hdrApplied = useExtension,
                )
            )
            add(
                Attempt(
                    selector = baseSelector,
                    photoMode = PhotoResolution.DEFAULT,
                    photoSize = null,
                    hdrSceneMode = false,
                    hdrApplied = false,
                )
            )
        }

        var lastError: Throwable? = null
        for ((index, attempt) in attempts.withIndex()) {
            try {
                cameraProvider.unbindAll()
                resetBoundRefs()
                bindUseCases(
                    cameraProvider = cameraProvider,
                    lifecycleOwner = lifecycleOwner,
                    view = view,
                    selector = attempt.selector,
                    request = request,
                    rotation = rotation,
                    attempt = attempt,
                    video = videoSetup,
                )
                val effectiveSize = attempt.photoSize
                    ?: imageCapture?.resolutionInfo?.resolution
                    ?: largestPhotoSize(lens, request.aspect)
                return Result.success(
                    BindResult(
                        hdrSupport = hdrSupport,
                        hdrApplied = attempt.hdrApplied,
                        photoSize = effectiveSize,
                        videoQualities = videoSetup?.qualities ?: emptyList(),
                        videoFpsOptions = videoSetup?.fpsOptions ?: emptyList(),
                        videoQuality = videoSetup?.quality,
                        videoFps = videoSetup?.fps,
                    )
                )
            } catch (t: Throwable) {
                lastError = t
                Log.w(TAG, "Bind percobaan ${index + 1} gagal", t)
            }
        }

        val message = lastError?.message ?: "Kamera gagal dibuka"
        onError?.invoke(message)
        return Result.failure(lastError ?: IllegalStateException(message))
    }

    private fun bindUseCases(
        cameraProvider: ProcessCameraProvider,
        lifecycleOwner: LifecycleOwner,
        view: PreviewView,
        selector: CameraSelector,
        request: BindRequest,
        rotation: Int,
        attempt: Attempt,
        video: VideoSetup?,
    ) {
        // Preview harus satu rasio dengan stream rekaman; bila tidak, CameraX
        // menolak kombinasi use case. Rasio diambil dari kualitas video.
        val previewAspect = video?.quality?.let { option ->
            if (option.height > 0) option.width.toFloat() / option.height else null
        }

        // Session callback dipasang pada Preview: satu callback per sesi cukup
        // untuk semua use case yang di-bind.
        val previewBuilder = Preview.Builder()
            .setTargetRotation(rotation)
            .setResolutionSelector(previewResolutionSelector(previewAspect))
        Camera2Interop.Extender(previewBuilder)
            .setSessionCaptureCallback(resultCallback)
        val previewUseCase = previewBuilder
            .build()
            .also { it.setSurfaceProvider(view.surfaceProvider) }

        // Mode video tidak memasang ImageCapture: preview + stream rekaman
        // sudah memakai dua surface, dan SurfaceConfigurationMap tidak selalu
        // sanggup menambah surface JPEG penuh di atasnya.
        val capture: ImageCapture? = if (request.mode == CaptureMode.PHOTO) {
            val captureBuilder = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .setTargetRotation(rotation)

            when (attempt.photoMode) {
                PhotoResolution.CAPPED -> attempt.photoSize?.let { size ->
                    captureBuilder.setResolutionSelector(
                        photoResolutionSelector(size, request.aspect)
                    )
                }
                PhotoResolution.LARGEST_FOR_ASPECT ->
                    captureBuilder.setResolutionSelector(aspectOnlySelector(request.aspect))
                PhotoResolution.DEFAULT -> Unit
            }

            if (request.lens.isFront) {
                // Screen flash selalu dipasang agar mode bisa diubah tanpa rebind.
                captureBuilder.setScreenFlash(screenFlash)
                captureBuilder.setFlashMode(
                    if (request.screenFlash) {
                        ImageCapture.FLASH_MODE_SCREEN
                    } else {
                        ImageCapture.FLASH_MODE_OFF
                    }
                )
            } else {
                // Scene mode HDR + auto-flash adalah kombinasi request yang tidak
                // dijamin valid. Saat HDR scene mode aktif, flash dipaksa OFF.
                val mode = if (attempt.hdrSceneMode) FlashMode.OFF else request.flashMode
                captureBuilder.setFlashMode(mode.toImageCaptureMode())
            }

            if (attempt.hdrSceneMode) {
                // Jalur Camera2: scene mode HDR hanya dipakai saat scene 18 tersedia.
                Camera2Interop.Extender(captureBuilder)
                    .setCaptureRequestOption(
                        CaptureRequest.CONTROL_MODE,
                        CameraMetadata.CONTROL_MODE_USE_SCENE_MODE,
                    )
                    .setCaptureRequestOption(
                        CaptureRequest.CONTROL_SCENE_MODE,
                        CameraMetadata.CONTROL_SCENE_MODE_HDR,
                    )
            }

            captureBuilder.build()
        } else {
            null
        }

        val videoUseCase: VideoCapture<Recorder>? =
            if (request.mode == CaptureMode.VIDEO) buildVideoCapture(video, request, rotation)
            else null

        val boundCamera: Camera = when {
            videoUseCase != null -> cameraProvider.bindToLifecycle(
                lifecycleOwner,
                selector,
                previewUseCase,
                videoUseCase,
            )
            capture != null -> cameraProvider.bindToLifecycle(
                lifecycleOwner,
                selector,
                previewUseCase,
                capture,
            )
            else -> cameraProvider.bindToLifecycle(
                lifecycleOwner,
                selector,
                previewUseCase,
            )
        }

        camera = boundCamera
        preview = previewUseCase
        imageCapture = capture
        videoCapture = videoUseCase
        boundLens = request.lens
        camera2Control = runCatching {
            Camera2CameraControl.from(boundCamera.cameraControl)
        }.onFailure {
            Log.w(TAG, "Camera2CameraControl tidak tersedia", it)
        }.getOrNull()
        proCaps = repository.proModeCaps(request.lens.cameraId)
        // Bind baru membuang semua opsi sesi: nilai Pro harus dipasang ulang.
        currentPro = null
        lastSensitivity = null
        lastExposureNs = null
        lastFocusDioptre = null
        lastFrameDurationNs = null
        autoGains = null
        autoTransform = null

        boundCamera.cameraInfo.zoomState.observeForever(zoomObserver)
    }

    fun unbind() {
        // Hanya stop, jangan close: CameraX masih perlu menuliskan moov atom
        // dan mengirim Finalize. Referensi recording dipertahankan agar
        // Finalize bisa menutupnya; file lama dibersihkan di sana.
        if (activeRecording != null && !stopRequested) {
            stopRequested = true
            activeRecording?.stop()
        }
        resetBoundRefs()
        provider?.unbindAll()
        previewView = null
    }

    private fun resetBoundRefs() {
        camera?.cameraInfo?.zoomState?.removeObserver(zoomObserver)
        camera = null
        preview = null
        imageCapture = null
        videoCapture = null
        boundLens = null
        camera2Control = null
        proCaps = null
        currentPro = null
        autoGains = null
        autoTransform = null
    }

    /** Rotasi layar berubah tanpa recreate Activity (configChanges aktif). */
    fun updateRotation(rotation: Int) {
        preview?.targetRotation = rotation
        imageCapture?.targetRotation = rotation
        videoCapture?.targetRotation = rotation
    }

    fun takePhoto(onSaved: (Uri) -> Unit, onFailure: (String) -> Unit) {
        val capture = imageCapture ?: run {
            onFailure("Kamera belum siap")
            return
        }

        previewView?.display?.rotation?.let { capture.targetRotation = it }

        val name = "IMG_${timestamp()}.jpg"

        val output: ImageCapture.OutputFileOptions
        val targetFile: File?

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_PICTURES}/OneCam",
                )
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            output = ImageCapture.OutputFileOptions.Builder(
                context.contentResolver,
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                values,
            ).build()
            targetFile = null
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                "OneCam",
            )
            if (!dir.exists() && !dir.mkdirs()) {
                onFailure("Folder Pictures/OneCam tidak bisa dibuat")
                return
            }
            val file = File(dir, name)
            output = ImageCapture.OutputFileOptions.Builder(file).build()
            targetFile = file
        }

        capture.takePicture(
            output,
            mainExecutor,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(results: ImageCapture.OutputFileResults) {
                    val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val pending = results.savedUri
                        if (pending != null) {
                            val clear = ContentValues().apply {
                                put(MediaStore.Images.Media.IS_PENDING, 0)
                            }
                            runCatching {
                                context.contentResolver.update(pending, clear, null, null)
                            }
                        }
                        pending
                    } else {
                        // insert bisa gagal di sebagian device; file tetap ada
                        // dan MediaScanner menambahkannya ke galeri.
                        targetFile?.let { insertPreQ(it) ?: Uri.fromFile(it) }
                    }

                    if (uri != null) {
                        onSaved(uri)
                    } else {
                        onFailure("Foto tersimpan tetapi gagal terdaftar di galeri")
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    Log.e(TAG, "takePicture gagal", exception)
                    onFailure(exception.message ?: "Gagal mengambil foto")
                }
            },
        )
    }

    private fun insertPreQ(file: File): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, file.name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
            put(MediaStore.Images.Media.DATA, file.absolutePath)
        }
        val uri = runCatching {
            context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        }.getOrNull()
        MediaScannerConnection.scanFile(
            context,
            arrayOf(file.absolutePath),
            arrayOf("image/jpeg"),
            null,
        )
        return uri
    }

    /**
     * Titik ketuk (koordinat view) -> metering. AF hanya disertakan bila lensa
     * benar-benar punya autofocus; lensa fixed-focus tetap mendapat AE.
     */
    suspend fun focusAt(x: Float, y: Float): TapResult {
        val boundCamera = camera ?: return TapResult.UNSUPPORTED
        val view = previewView ?: return TapResult.UNSUPPORTED
        val lens = boundLens ?: return TapResult.UNSUPPORTED

        val factory = runCatching { view.meteringPointFactory }.getOrNull()
            ?: return TapResult.UNSUPPORTED

        val hasAf = lens.capabilities.supportsAutoFocus
        val modes = if (hasAf) {
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
        } else {
            FocusMeteringAction.FLAG_AE
        }

        val point = runCatching { factory.createPoint(x, y) }.getOrNull()
            ?: return TapResult.UNSUPPORTED

        val action = FocusMeteringAction.Builder(point, modes)
            .setAutoCancelDuration(4, TimeUnit.SECONDS)
            .build()

        return runCatching {
            val result = boundCamera.cameraControl.startFocusAndMetering(action).await()
            when {
                !hasAf -> TapResult.METERED
                result.isFocusSuccessful -> TapResult.FOCUSED
                else -> TapResult.FOCUS_FAILED
            }
        }.getOrElse { error ->
            Log.w(TAG, "focusAt gagal", error)
            TapResult.UNSUPPORTED
        }
    }

    fun setFlashMode(mode: FlashMode) {
        val capture = imageCapture ?: return
        if (boundLens?.isFront == true) return
        capture.flashMode = mode.toImageCaptureMode()
    }

    /** Kamera depan: nyalakan/matikan screen flash tanpa binding ulang. */
    fun setScreenFlashEnabled(enabled: Boolean) {
        val capture = imageCapture ?: return
        if (boundLens?.isFront != true) return
        capture.flashMode = if (enabled) {
            ImageCapture.FLASH_MODE_SCREEN
        } else {
            ImageCapture.FLASH_MODE_OFF
        }
    }

    /** Batas Pro untuk lensa yang sedang ter-bind. */
    fun activeProCaps(): ProModeCaps? = proCaps

    /** Nilai sensor terakhir untuk menyemai slider Pro. */
    fun proSnapshot(): ProSnapshot? {
        val caps = proCaps ?: return null
        return ProSnapshot(
            sensitivity = lastSensitivity?.coerceIn(caps.isoMin, caps.isoMax),
            exposureNs = lastExposureNs?.coerceIn(caps.exposureMinNs, caps.exposureMaxNs)
                ?.takeIf { caps.supportsShutter },
            focusDioptre = lastFocusDioptre?.coerceIn(0f, caps.focusMaxDioptre),
        )
    }

    /**
     * Terapkan pengaturan Pro ke sesi berjalan lewat
     * [Camera2CameraControl.setCaptureRequestOptions]; tidak ada rebind,
     * sehingga preview dan foto langsung ikut berubah.
     *
     * Semua key dibangun ulang setiap panggilan karena API ini MENGGANTI
     * seluruh opsi sebelumnya, bukan menambah. `enabled = false` menghapus
     * semua opsi sehingga kamera kembali ke auto CameraX.
     */
    suspend fun applyProSettings(settings: ProSettings): Result<Unit> =
        proApplyMutex.withLock {
            val control = camera2Control
                ?: return@withLock Result.failure(
                    IllegalStateException("Kamera belum siap untuk Pro Mode")
                )
            currentPro = settings
            runCatching {
                if (!settings.enabled) {
                    control.clearCaptureRequestOptions().await()
                } else {
                    val caps = proCaps ?: error("Batas Pro tidak tersedia")
                    val options = buildProOptions(settings, caps)
                    control.setCaptureRequestOptions(options).await()
                }
            }.onFailure {
                Log.w(TAG, "applyProSettings gagal", it)
            }
        }

    private fun buildProOptions(
        settings: ProSettings,
        caps: ProModeCaps,
    ): CaptureRequestOptions {
        val builder = CaptureRequestOptions.Builder()

        applyManualExposure(builder, settings, caps)
        applyWhiteBalance(builder, settings, caps)
        applyManualFocus(builder, settings, caps)
        applyEv(builder, settings, caps)

        return builder.build()
    }

    private fun applyManualExposure(
        builder: CaptureRequestOptions.Builder,
        settings: ProSettings,
        caps: ProModeCaps,
    ) {
        val isoWanted = settings.isoManual && caps.supportsIso
        val shutterWanted = settings.shutterManual && caps.supportsShutter

        if (!isoWanted && !shutterWanted) {
            // Auto penuh: biarkan CameraX mengatur AE. Compensasi EV diurus
            // applyEv (hanya berlaku saat AE menyala).
            return
        }

        builder.setCaptureRequestOption(
            CaptureRequest.CONTROL_AE_MODE,
            CameraMetadata.CONTROL_AE_MODE_OFF,
        )

        // AE_MODE_OFF mematikan auto untuk ISO DAN shutter sekaligus. Kontrol
        // yang masih "auto" memakai nilai terakhir dari sensor supaya
        // kecerahan tidak meloncat saat slider lain digeser.
        val iso = if (isoWanted) {
            settings.iso.coerceIn(caps.isoMin, caps.isoMax)
        } else {
            (lastSensitivity ?: caps.defaultIso()).coerceIn(caps.isoMin, caps.isoMax)
        }
        val exposureNs = if (shutterWanted) {
            settings.shutterNs.coerceIn(caps.exposureMinNs, caps.exposureMaxNs)
        } else {
            (lastExposureNs ?: caps.defaultShutterNs())
                .coerceIn(caps.exposureMinNs, caps.exposureMaxNs)
        }

        // Exposure tidak boleh melebihi frame maksimum yang dilaporkan sensor.
        val safeExposure = if (caps.maxFrameDurationNs > 0L) {
            exposureNs.coerceAtMost(caps.maxFrameDurationNs)
        } else {
            exposureNs
        }

        // SENSOR_FRAME_DURATION wajib >= SENSOR_EXPOSURE_TIME. Memakai frame
        // terakhir sebagai lantai menjaga frame rate saat shutter dipendekkan,
        // lalu dijepit ke batas sensor.
        val floorFrame = lastFrameDurationNs ?: (1_000_000_000L / 30L)
        var frame = maxOf(safeExposure, floorFrame)
        if (caps.maxFrameDurationNs > 0L) {
            frame = frame.coerceAtMost(caps.maxFrameDurationNs)
        }
        frame = frame.coerceAtLeast(safeExposure)

        builder.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, iso)
        builder.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, safeExposure)
        builder.setCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION, frame)
    }

    private fun applyWhiteBalance(
        builder: CaptureRequestOptions.Builder,
        settings: ProSettings,
        caps: ProModeCaps,
    ) {
        if (settings.kelvinManual && caps.supportsKelvin) {
            val base = autoGains ?: RggbChannelVector(1f, 1f, 1f, 1f)
            val gains = KelvinGains.gainsFor(base, settings.kelvin)
            builder.setCaptureRequestOption(
                CaptureRequest.CONTROL_AWB_MODE,
                CameraMetadata.CONTROL_AWB_MODE_OFF,
            )
            builder.setCaptureRequestOption(
                CaptureRequest.COLOR_CORRECTION_MODE,
                CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX,
            )
            // Transform terakhir dipakai ulang supaya hanya gain warna yang
            // berubah, bukan matriks warna ISP-nya.
            autoTransform?.let { transform ->
                builder.setCaptureRequestOption(
                    CaptureRequest.COLOR_CORRECTION_TRANSFORM,
                    transform,
                )
            }
            builder.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_GAINS, gains)
            return
        }

        val mode = if (caps.awbPresets.any { it.mode == settings.awbMode }) {
            settings.awbMode
        } else {
            CameraMetadata.CONTROL_AWB_MODE_AUTO
        }
        builder.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, mode)
    }

    private fun applyManualFocus(
        builder: CaptureRequestOptions.Builder,
        settings: ProSettings,
        caps: ProModeCaps,
    ) {
        if (settings.focusManual && caps.supportsFocus) {
            builder.setCaptureRequestOption(
                CaptureRequest.CONTROL_AF_MODE,
                CameraMetadata.CONTROL_AF_MODE_OFF,
            )
            builder.setCaptureRequestOption(
                CaptureRequest.LENS_FOCUS_DISTANCE,
                settings.focusDioptre.coerceIn(0f, caps.focusMaxDioptre),
            )
            return
        }
        // Kembali ke AF: continuous picture bila tersedia, selain itu AUTO.
        val lens = boundLens ?: return
        val mode = when {
            lens.capabilities.focusModes.contains(
                CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            ) -> CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            lens.capabilities.focusModes.contains(CameraMetadata.CONTROL_AF_MODE_AUTO) ->
                CameraMetadata.CONTROL_AF_MODE_AUTO
            else -> return
        }
        builder.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, mode)
    }

    private fun applyEv(
        builder: CaptureRequestOptions.Builder,
        settings: ProSettings,
        caps: ProModeCaps,
    ) {
        if (!caps.supportsEv) return
        // Kompensasi EV hanya dihormati saat AE menyala. Bila ISO/shutter
        // manual, AE_MODE_OFF membuat nilai ini diabaikan kamera.
        val aeAuto = !(settings.isoManual && caps.supportsIso) &&
            !(settings.shutterManual && caps.supportsShutter)
        if (!aeAuto) return

        val index = (settings.ev / caps.evStep).roundToInt()
            .coerceIn(caps.evMinIndex, caps.evMaxIndex)
        builder.setCaptureRequestOption(
            CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
            index,
        )
    }

    /**
     * Mulai rekaman.
     *
     * Event Finalize ditangani di dalam engine: recording ditutup, file pre-Q
     * didaftarkan, lalu event diteruskan ke [onEvent]. Dengan begitu ViewModel
     * tidak perlu memegang referensi [Recording] dan event dari rekaman lama
     * (generasi berbeda) tidak bisa mengubah state rekaman yang baru.
     */
    fun startRecording(
        withAudio: Boolean,
        onEvent: (VideoRecordEvent) -> Unit,
    ): Result<Unit> = runCatching {
        val capture = videoCapture ?: error("Mode video belum siap")
        // Recording lama yang sudah diminta stop tidak boleh memblokir
        // rekaman berikutnya bila Finalize-nya tidak pernah datang (mis. bind
        // ulang mematikan sesi lebih dulu).
        if (activeRecording != null) {
            if (!stopRequested) error("Perekaman sudah berjalan")
            runCatching { activeRecording?.close() }
            activeRecording = null
        }

        videoFile = null
        stopRequested = false
        val name = "VID_${timestamp()}.mp4"

        // API 29+: MediaStore dengan RELATIVE_PATH (status pending file
        // ditangani CameraX sendiri). API 26-28: MediaStore belum punya
        // RELATIVE_PATH, jadi tulis ke file nyata lalu daftarkan lewat
        // MediaScanner saat rekaman final.
        var pending = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(
                    MediaStore.Video.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_MOVIES}/OneCam",
                )
            }
            val output = MediaStoreOutputOptions.Builder(
                context.contentResolver,
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            ).setContentValues(values).build()
            capture.output.prepareRecording(context, output)
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                "OneCam",
            )
            if (!dir.exists() && !dir.mkdirs()) {
                error("Folder Movies/OneCam tidak bisa dibuat")
            }
            val file = File(dir, name)
            videoFile = file
            capture.output.prepareRecording(context, FileOutputOptions.Builder(file).build())
        }

        if (withAudio && hasAudioPermission()) {
            pending = pending.withAudioEnabled()
        }

        var recording: Recording? = null
        recording = pending.start(mainExecutor) { event ->
            if (event is VideoRecordEvent.Finalize) {
                // Hanya Finalize milik rekaman aktif yang boleh menutup state;
                // event telat dari rekaman sebelumnya diabaikan.
                if (recording != null && activeRecording === recording) {
                    activeRecording = null
                    stopRequested = false
                    runCatching { recording?.close() }
                        .onFailure { Log.w(TAG, "close recording gagal", it) }
                    registerLegacyVideo()
                }
            }
            onEvent(event)
        }
        activeRecording = recording
    }.onFailure {
        Log.e(TAG, "startRecording gagal", it)
        onError?.invoke(it.message ?: "Gagal merekam video")
    }

    /** Daftarkan file video pre-Q ke galeri setelah rekaman final. */
    private fun registerLegacyVideo() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return
        val file = videoFile ?: return
        if (!file.exists()) return
        MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf("video/mp4"), null)
        videoFile = null
    }

    /** Minta stop; referensi recording tetap ada sampai Finalize tiba. */
    fun stopRecording() {
        // stop() ganda tidak berbahaya di CameraX, tapi dihindari agar event
        // Finalize tidak terpicu dua kali.
        if (stopRequested) return
        stopRequested = true
        activeRecording?.stop()
    }

    fun setZoom(linear: Float) {
        val zoomState = camera?.cameraInfo?.zoomState?.value ?: return
        val ratio = zoomState.minZoomRatio +
            (zoomState.maxZoomRatio - zoomState.minZoomRatio) * linear.coerceIn(0f, 1f)
        camera?.cameraControl?.setZoomRatio(ratio)
    }

    /** Pinch: kalikan rasio zoom saat ini, dijepit ke rentang device. */
    fun zoomBy(factor: Float) {
        val zoomState = camera?.cameraInfo?.zoomState?.value ?: return
        val ratio = (zoomState.zoomRatio * factor)
            .coerceIn(zoomState.minZoomRatio, zoomState.maxZoomRatio)
        camera?.cameraControl?.setZoomRatio(ratio)
    }

    fun currentZoomState(): ZoomState? = camera?.cameraInfo?.zoomState?.value

    /**
     * Membaca dukungan rekaman dari [CameraInfo] kamera yang akan di-bind.
     * Kualitas disaring ke ≤ FHD; FPS hanya 15/30 bila rentang AE memuatnya.
     */
    private fun resolveVideoSetup(
        cameraProvider: ProcessCameraProvider,
        lens: LensInfo,
        request: BindRequest,
    ): VideoSetup {
        val info = cameraInfoFor(cameraProvider, lens)
        val qualities = info?.let { VideoOptions.fromCameraInfo(it) } ?: emptyList()
        val fpsOptions = VideoOptions.fpsOptions(lens.capabilities.fpsRanges)

        val fps = request.videoFps?.takeIf { it in fpsOptions } ?: fpsOptions.firstOrNull()
        // Rentang harus salah satu yang dilaporkan device, bukan Range(fps,fps)
        // buatan sendiri.
        val fpsRange = fps
            ?.let { VideoOptions.fpsRangeFor(lens.capabilities.fpsRanges, it) }
            ?.let { Range(it.first, it.last) }

        // Kualitas hanya diambil dari yang benar-benar didukung CameraX.
        // Memaksa QualitySelector untuk kualitas yang tidak terdaftar akan
        // menggagalkan bind dan ikut mematikan preview, jadi tidak ada
        // tebakan dari ukuran StreamConfigurationMap.
        val resolvedQuality = qualities
            .firstOrNull { it.quality == request.videoQuality }
            ?: qualities.firstOrNull()

        return VideoSetup(
            qualities = qualities,
            fpsOptions = fpsOptions,
            quality = resolvedQuality,
            fps = fps,
            fpsRange = fpsRange,
        )
    }

    /** Cari [CameraInfo] milik lensa tanpa mengandalkan ID hardcoded. */
    private fun cameraInfoFor(
        cameraProvider: ProcessCameraProvider,
        lens: LensInfo,
    ): CameraInfo? = cameraProvider.availableCameraInfos.firstOrNull { info ->
        val id = runCatching { Camera2CameraInfo.from(info).cameraId }.getOrNull()
        id == lens.cameraId || (lens.aliasOf != null && id == lens.aliasOf)
    }

    /**
     * Recorder + VideoCapture dengan kualitas terpilih, FPS dari Camera2
     * Interop, dan stabilisasi selalu OFF (device hanya mendukung OFF).
     */
    private fun buildVideoCapture(
        video: VideoSetup?,
        request: BindRequest,
        rotation: Int,
    ): VideoCapture<Recorder>? {
        val quality = video?.quality ?: return null

        val recorder = Recorder.Builder()
            .setQualitySelector(
                QualitySelector.from(
                    quality.quality,
                    FallbackStrategy.lowerQualityOrHigherThan(Quality.SD),
                )
            )
            .build()

        val builder = VideoCapture.Builder(recorder)
            .setTargetRotation(rotation)
            // EIS/OIS tidak tersedia di device ini; eksplisit OFF agar tidak
            // ada crop tambahan di luar kendali.
            .setVideoStabilizationEnabled(false)

        val interop = Camera2Interop.Extender(builder)
        video.fpsRange?.let { range ->
            // Dua jalur: target frame rate untuk encoder/muxer, dan opsi
            // Camera2 supaya sensor benar-benar memakai rentang AE itu.
            builder.setTargetFrameRate(range)
            interop.setCaptureRequestOption(
                CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                range,
            )
        }
        // Continuous AF hanya pada lensa yang benar-benar mendukung AF.
        request.lens.capabilities.continuousVideoAfMode?.let { afMode ->
            interop.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, afMode)
        }

        return builder.build()
    }

    /**
     * Preview dibatasi maksimal 1920x1080. Filter dipakai (bukan hanya
     * strategy) supaya tidak pernah memilih resolusi di atas batas itu.
     */
    private fun previewResolutionSelector(aspect: Float? = null): ResolutionSelector {
        val builder = ResolutionSelector.Builder()
            .setResolutionFilter { sizes, _ ->
                val capped = sizes.filter { it.width <= 1920 && it.height <= 1080 }
                if (capped.isEmpty()) sizes else capped
            }
            .setAllowedResolutionMode(
                ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE
            )

        // Saat merekam, preview diusahakan serasio dengan stream rekaman agar
        // framing yang tampak sama dengan hasil tersimpan. Rasio lain (mis.
        // 3:2 pada SD 720x480) sengaja tidak dipaksa: lebih baik preview
        // memakai rasio terdekat daripada bind gagal.
        val aspectStrategy = when {
            aspect == null -> null
            abs(aspect - 4.0 / 3.0) < 0.05 -> AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
            abs(aspect - 16.0 / 9.0) < 0.05 -> AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
            else -> null
        }

        if (aspectStrategy != null) {
            builder.setAspectRatioStrategy(aspectStrategy)
        } else {
            // Mode foto (atau rasio video non-standar): resolusi tertinggi di
            // bawah cap.
            builder.setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
        }

        return builder.build()
    }

    private fun photoResolutionSelector(
        size: Size,
        aspect: AspectOption,
    ): ResolutionSelector {
        val aspectRatioStrategy = when (aspect) {
            AspectOption.RATIO_4_3 -> AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
            AspectOption.RATIO_16_9 -> AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
        }

        return ResolutionSelector.Builder()
            .setAspectRatioStrategy(aspectRatioStrategy)
            .setResolutionStrategy(
                ResolutionStrategy(
                    size,
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER,
                )
            )
            .setAllowedResolutionMode(
                ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE
            )
            .build()
    }

    /** Rasio saja: CameraX memilih resolusi tertinggi yang tersedia. */
    private fun aspectOnlySelector(aspect: AspectOption): ResolutionSelector {
        val aspectRatioStrategy = when (aspect) {
            AspectOption.RATIO_4_3 -> AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
            AspectOption.RATIO_16_9 -> AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
        }
        return ResolutionSelector.Builder()
            .setAspectRatioStrategy(aspectRatioStrategy)
            .setAllowedResolutionMode(
                ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE
            )
            .build()
    }

    /**
     * Ukuran JPEG terbesar yang benar-benar ada di StreamConfigurationMap
     * untuk rasio terpilih, dibatasi 4000x3000 (4:3) / 4000x2256 (16:9).
     */
    private fun pickPhotoSize(lens: LensInfo, aspect: AspectOption): Size? {
        val sizes = repository.jpegSizes(lens.cameraId)
        if (sizes.isEmpty()) return null

        val capWidth = 4000
        val capHeight = if (aspect == AspectOption.RATIO_4_3) 3000 else 2256
        val targetRatio = if (aspect == AspectOption.RATIO_4_3) 4.0 / 3.0 else 16.0 / 9.0

        val withinCap = sizes.filter { it.width <= capWidth && it.height <= capHeight }
        if (withinCap.isEmpty()) return null

        val matching = withinCap.filter {
            it.height > 0 && abs(it.width.toDouble() / it.height - targetRatio) < 0.02
        }

        return (matching.ifEmpty { withinCap })
            .maxByOrNull { it.width.toLong() * it.height }
    }

    /** Ukuran JPEG terbesar di map untuk rasio terpilih, tanpa batas 4000 px. */
    private fun largestPhotoSize(lens: LensInfo, aspect: AspectOption): Size? {
        val sizes = repository.jpegSizes(lens.cameraId)
        if (sizes.isEmpty()) return null

        val targetRatio = if (aspect == AspectOption.RATIO_4_3) 4.0 / 3.0 else 16.0 / 9.0
        val matching = sizes.filter {
            it.height > 0 && abs(it.width.toDouble() / it.height - targetRatio) < 0.02
        }
        return (matching.ifEmpty { sizes }).maxByOrNull { it.width.toLong() * it.height }
    }

    private fun lensSelector(lens: LensInfo): CameraSelector =
        CameraSelector.Builder()
            .addCameraFilter { cameraInfos ->
                val candidates = cameraInfos.filter { info ->
                    val id = Camera2CameraInfo.from(info).cameraId
                    id == lens.cameraId || (lens.aliasOf != null && id == lens.aliasOf)
                }
                if (candidates.isEmpty()) cameraInfos else candidates
            }
            .build()

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.RECORD_AUDIO,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private suspend fun <T> awaitFuture(future: ListenableFuture<T>): T =
        suspendCancellableCoroutine { cont ->
            future.addListener(
                {
                    if (cont.isActive) {
                        runCatching { future.get() }
                            .onSuccess { cont.resume(it) }
                            .onFailure { cont.resumeWithException(it) }
                    }
                },
                mainExecutor,
            )
        }

    private suspend fun <T> ListenableFuture<T>.await(): T = awaitFuture(this)

    private fun FlashMode.toImageCaptureMode(): Int = when (this) {
        FlashMode.OFF -> ImageCapture.FLASH_MODE_OFF
        FlashMode.AUTO -> ImageCapture.FLASH_MODE_AUTO
        FlashMode.ON -> ImageCapture.FLASH_MODE_ON
    }

    private fun timestamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(System.currentTimeMillis())

    companion object {
        private const val TAG = "OneCamEngine"
    }
}
