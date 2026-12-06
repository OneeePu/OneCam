package com.onecam.app.camera

import android.hardware.camera2.CameraCharacteristics
import kotlin.math.sqrt

/**
 * Kemampuan nyata satu kamera, dibaca dari [CameraCharacteristics].
 * Semua angka berasal dari device, bukan konstanta hardcoded.
 */
data class LensCapabilities(
    val jpegWidth: Int,
    val jpegHeight: Int,
    val rawWidth: Int,
    val rawHeight: Int,
    val supportsRaw: Boolean,
    val isoMin: Int,
    val isoMax: Int,
    val exposureMinNs: Long,
    val exposureMaxNs: Long,
    val manualSensor: Boolean,
    val manualPostProcessing: Boolean,
    val minFocusDistance: Float,
    val focusModes: Set<Int>,
    val hasFlash: Boolean,
    val maxZoom: Float,
    val sceneModes: Set<Int>,
    val awbModes: List<Int>,
    val fpsRanges: List<IntRange>,
    val supportsOis: Boolean,
    val hardwareLevel: Int,
    val maxVideoWidth: Int,
    val maxVideoHeight: Int,
    val maxVideoLabel: String,
    val sensorWidthMm: Float,
    val sensorHeightMm: Float,
) {
    /** HDR lewat Camera2 scene mode (CONTROL_SCENE_MODE_HDR). */
    val supportsHdrSceneMode: Boolean
        get() = sceneModes.contains(CameraCharacteristics.CONTROL_SCENE_MODE_HDR)

    /**
     * Fokus manual: Camera2 hanya butuh AF_MODE_OFF + rentang dioptri > 0.
     * Kamera fixed-focus (ultrawide/2MP/depan) melaporkan OFF tetapi
     * LENS_INFO_MINIMUM_FOCUS_DISTANCE = 0, jadi tidak dianggap manual.
     */
    val supportsManualFocus: Boolean
        get() = minFocusDistance > 0f &&
            focusModes.contains(CameraCharacteristics.CONTROL_AF_MODE_OFF)

    val supportsAutoFocus: Boolean
        get() = focusModes.any {
            it == CameraCharacteristics.CONTROL_AF_MODE_AUTO ||
                it == CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_PICTURE ||
                it == CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_VIDEO ||
                it == CameraCharacteristics.CONTROL_AF_MODE_MACRO
        }

    /**
     * Mode AF untuk rekaman video: continuous hanya bila lensa memang
     * mendukung AF. Lensa fixed-focus mengembalikan null sehingga CameraX
     * memakai mode OFF bawaan; tidak ada AF yang dipaksakan.
     */
    val continuousVideoAfMode: Int?
        get() = when {
            !supportsAutoFocus -> null
            focusModes.contains(CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_VIDEO) ->
                CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            focusModes.contains(CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_PICTURE) ->
                CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            else -> null
        }

    val supportsManualExposure: Boolean
        get() = manualSensor && exposureMaxNs > exposureMinNs && exposureMinNs > 0L

    val supportsManualIso: Boolean
        get() = manualSensor && isoMax > isoMin && isoMin > 0

    val supportsManualWhiteBalance: Boolean
        get() = awbModes.isNotEmpty()

    val supportsZoom: Boolean
        get() = maxZoom > 1.01f

    val megapixels: Int
        get() = Math.round(jpegWidth * jpegHeight / 1_000_000f)

    companion object {
        fun videoLabel(width: Int, height: Int): String = when {
            width <= 0 || height <= 0 -> "-"
            height >= 2160 -> "4K UHD"
            height >= 1080 -> "FHD 1080p"
            height >= 720 -> "HD 720p"
            else -> "${height}p"
        }
    }
}

data class LensInfo(
    val cameraId: String,
    val facing: Int,
    val focalLength: Float,
    val capabilities: LensCapabilities,
    val label: String,
    /** ID kamera asli bila lensa ini alias (mis. 5 -> 0). */
    val aliasOf: String? = null,
) {
    val isFront: Boolean
        get() = facing == CameraCharacteristics.LENS_FACING_FRONT

    val sensorDiagonalMm: Float
        get() {
            val w = capabilities.sensorWidthMm
            val h = capabilities.sensorHeightMm
            return if (w > 0f && h > 0f) sqrt(w * w + h * h) else 0f
        }

    /** FOV horizontal (derajat) dari lebar sensor + focal length. */
    val horizontalFovDegrees: Float
        get() {
            val width = capabilities.sensorWidthMm
            if (width <= 0f || focalLength <= 0f) return 0f
            return Math.toDegrees(
                (2.0 * kotlin.math.atan(width / (2.0 * focalLength)))
            ).toFloat()
        }

    /**
     * Rasio pembesaran relatif terhadap lensa [other] (1.0 = framing sama,
     * <1 = lebih lebar). Dihitung dari FOV horizontal, bukan dari ID kamera.
     */
    fun framingRatioTo(other: LensInfo): Float {
        val mine = horizontalFovDegrees
        val theirs = other.horizontalFovDegrees
        if (mine <= 0f || theirs <= 0f) return 1f
        val mineTan = kotlin.math.tan(Math.toRadians(mine / 2.0))
        val theirsTan = kotlin.math.tan(Math.toRadians(theirs / 2.0))
        if (mineTan <= 0.0 || theirsTan <= 0.0) return 1f
        return (theirsTan / mineTan).toFloat()
    }
}

enum class CaptureMode { PHOTO, VIDEO }

/** Mode flash foto. Kamera depan memakai screen flash saat ON. */
enum class FlashMode { OFF, AUTO, ON }

/** Dukungan HDR: ekstensi CameraX, scene mode Camera2, atau tidak ada. */
enum class HdrSupport { EXTENSION, SCENE_MODE, NONE }

/** Rasio output foto yang dipakai ResolutionSelector. */
enum class AspectOption(val label: String) {
    RATIO_4_3("4:3"),
    RATIO_16_9("16:9"),
}
