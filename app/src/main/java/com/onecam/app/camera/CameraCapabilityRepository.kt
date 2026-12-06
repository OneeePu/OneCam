package com.onecam.app.camera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.MediaRecorder
import android.util.Log
import android.util.Range
import android.util.Size
import kotlin.math.abs

/**
 * Membaca semua kamera publik lewat CameraManager.
 *
 * Tidak ada ID hardcoded: kamera dikenali lewat LENS_FACING + focal length.
 * Alias (mis. 5 = alias 0) dideteksi dengan membandingkan karakteristik inti,
 * tidak ditampilkan dua kali, dan hanya dipakai sebagai cadangan.
 */
class CameraCapabilityRepository(private val context: Context) {

    private val cameraManager: CameraManager =
        context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    /** Lensa unik: belakang dulu (focal ascending), lalu depan. */
    fun loadLenses(): List<LensInfo> {
        val ids = runCatching { cameraManager.cameraIdList }.getOrElse {
            Log.e(TAG, "cameraIdList gagal dibaca", it)
            emptyArray()
        }

        data class Entry(val chars: CameraCharacteristics, val info: LensInfo)

        val entries = mutableListOf<Entry>()
        for (id in ids) {
            val chars = runCatching { cameraManager.getCameraCharacteristics(id) }.getOrNull()
                ?: continue
            val info = runCatching { readLens(id, chars) }.getOrElse {
                Log.w(TAG, "Karakteristik kamera $id tidak lengkap, dilewati", it)
                null
            } ?: continue
            entries += Entry(chars, info)
        }

        entries.sortBy { it.info.cameraId.toIntOrNull() ?: Int.MAX_VALUE }

        val unique = mutableListOf<Entry>()
        for (entry in entries) {
            val original = unique.firstOrNull { sameHardware(it.chars, entry.chars) }
            if (original == null) {
                unique += entry
            } else {
                unique += Entry(entry.chars, original.info.copy(aliasOf = original.info.cameraId))
            }
        }

        val primary = unique.filter { it.info.aliasOf == null }.map { it.info }
        val result = if (primary.isNotEmpty()) primary else unique.map { it.info }

        return result.sortedWith(
            compareBy<LensInfo> { if (it.isFront) 1 else 0 }
                .thenBy { it.focalLength }
                .thenBy { it.cameraId.toIntOrNull() ?: Int.MAX_VALUE }
        )
    }

    /** Karakteristik mentah untuk Camera2 Interop. */
    fun characteristicsOf(cameraId: String): CameraCharacteristics? =
        runCatching { cameraManager.getCameraCharacteristics(cameraId) }.getOrNull()

    /**
     * Batas dan dukungan Pro Mode untuk satu kamera.
     *
     * Setiap kontrol hanya dianggap didukung bila key Camera2-nya benar-benar
     * ada DAN capability hardware yang dibutuhkan tersedia. Kontrol yang tidak
     * didukung diberi alasan untuk ditampilkan di UI (tidak ada kontrol palsu).
     * Null hanya bila karakteristik kamera tidak bisa dibaca.
     */
    fun proModeCaps(cameraId: String): ProModeCaps? {
        val chars = characteristicsOf(cameraId) ?: return null
        val level = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
            ?: CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
        val rawCaps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet()
            ?: emptySet()
        val manualSensor = level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL ||
            level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 ||
            rawCaps.contains(
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR
            )
        val manualPost = rawCaps.contains(
            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING
        )

        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val exposureRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val maxFrame = chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION) ?: 0L
        val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val focusModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toSet()
            ?: emptySet()
        val awbModes = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.toSet()
            ?: emptySet()
        val evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val evStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)

        val isoMin = isoRange?.lower ?: 0
        val isoMax = isoRange?.upper ?: 0
        val expMin = exposureRange?.lower ?: 0L
        val expMax = exposureRange?.upper ?: 0L

        val isoDisabled = when {
            !manualSensor -> "Butuh capability MANUAL_SENSOR"
            isoMin <= 0 || isoMax <= isoMin -> "Rentang ISO tidak tersedia"
            else -> null
        }
        val shutterDisabled = when {
            !manualSensor -> "Butuh capability MANUAL_SENSOR"
            expMin <= 0L || expMax <= expMin -> "Rentang shutter tidak tersedia"
            else -> null
        }
        val focusDisabled = when {
            !manualSensor -> "Butuh capability MANUAL_SENSOR"
            minFocus <= 0f -> "Lensa fixed-focus"
            !focusModes.contains(CameraCharacteristics.CONTROL_AF_MODE_OFF) ->
                "AF_MODE_OFF tidak didukung"
            else -> null
        }
        val kelvinDisabled = when {
            !manualPost -> "Butuh capability MANUAL_POST_PROCESSING"
            !awbModes.contains(CameraMetadata.CONTROL_AWB_MODE_OFF) ->
                "AWB_MODE_OFF tidak didukung"
            else -> null
        }
        val evStepValue = evStep?.toFloat() ?: 0f
        val evDisabled = when {
            evRange == null -> "AE compensation tidak tersedia"
            evStepValue <= 0f -> "Step AE compensation tidak valid"
            else -> null
        }

        val presets = buildList {
            if (awbModes.contains(CameraMetadata.CONTROL_AWB_MODE_AUTO)) {
                add(AwbPreset(CameraMetadata.CONTROL_AWB_MODE_AUTO, "Auto"))
            }
            AWB_PRESET_LABELS.forEach { (mode, label) ->
                if (awbModes.contains(mode)) add(AwbPreset(mode, label))
            }
        }

        val summary = buildList {
            add(if (manualSensor) "MANUAL_SENSOR" else "tanpa MANUAL_SENSOR")
            if (manualPost) add("MANUAL_POST")
            add("RAW=${rawCaps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)}")
        }.joinToString(" · ")

        return ProModeCaps(
            hardwareLevel = level,
            capabilitySummary = summary,
            isoMin = isoMin,
            isoMax = isoMax,
            exposureMinNs = expMin,
            exposureMaxNs = expMax,
            maxFrameDurationNs = maxFrame,
            focusMaxDioptre = minFocus,
            evMinIndex = evRange?.lower ?: 0,
            evMaxIndex = evRange?.upper ?: 0,
            evStep = evStepValue,
            awbPresets = presets,
            isoDisabledReason = isoDisabled,
            shutterDisabledReason = shutterDisabled,
            focusDisabledReason = focusDisabled,
            kelvinDisabledReason = kelvinDisabled,
            evDisabledReason = evDisabled,
        )
    }

    /** Ukuran JPEG yang benar-benar didukung sensor (dicek dari StreamConfigurationMap). */
    fun jpegSizes(cameraId: String): List<Size> {
        val chars = characteristicsOf(cameraId) ?: return emptyList()
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return emptyList()
        return map.getOutputSizes(ImageFormat.JPEG)?.toList()?.sortedByDescending {
            it.width.toLong() * it.height
        } ?: emptyList()
    }

    private fun sameHardware(a: CameraCharacteristics, b: CameraCharacteristics): Boolean {
        if (a.get(CameraCharacteristics.LENS_FACING) != b.get(CameraCharacteristics.LENS_FACING)) {
            return false
        }
        val fla = a.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val flb = b.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        if (fla == null || flb == null || abs(fla - flb) > 0.01f) return false
        if (a.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE) !=
            b.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        ) return false
        return a.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ==
            b.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
    }

    private fun readLens(id: String, chars: CameraCharacteristics): LensInfo? {
        val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: return null
        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.minOrNull() ?: return null
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return null

        val jpeg = largest(map.getOutputSizes(ImageFormat.JPEG)) ?: Size(0, 0)
        val rawMax = largest(map.getOutputSizes(ImageFormat.RAW_SENSOR))

        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val exposureRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val focusModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toSet()
            ?: emptySet()
        val flash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        val maxZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
        val sceneModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)?.toSet()
            ?: emptySet()
        val awbModes = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.toList()
            ?: emptyList()
        val fpsRanges = parseFpsRanges(
            chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        )
        val ois = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            ?.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
        val level = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
            ?: CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
        val rawCaps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet()
            ?: emptySet()
        val physical = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val video = resolveMaxVideo(map)

        val caps = LensCapabilities(
            jpegWidth = jpeg.width,
            jpegHeight = jpeg.height,
            rawWidth = rawMax?.width ?: 0,
            rawHeight = rawMax?.height ?: 0,
            supportsRaw = rawMax != null &&
                rawCaps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW),
            isoMin = isoRange?.lower ?: 0,
            isoMax = isoRange?.upper ?: 0,
            exposureMinNs = exposureRange?.lower ?: 0L,
            exposureMaxNs = exposureRange?.upper ?: 0L,
            manualSensor = level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL ||
                level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 ||
                rawCaps.contains(
                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR
                ),
            manualPostProcessing = rawCaps.contains(
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING
            ),
            minFocusDistance = minFocus,
            focusModes = focusModes,
            hasFlash = flash,
            maxZoom = maxZoom,
            sceneModes = sceneModes,
            awbModes = awbModes,
            fpsRanges = fpsRanges,
            supportsOis = ois,
            hardwareLevel = level,
            maxVideoWidth = video?.width ?: 0,
            maxVideoHeight = video?.height ?: 0,
            maxVideoLabel = LensCapabilities.videoLabel(video?.width ?: 0, video?.height ?: 0),
            sensorWidthMm = physical?.width ?: 0f,
            sensorHeightMm = physical?.height ?: 0f,
        )

        return LensInfo(
            cameraId = id,
            facing = facing,
            focalLength = focal,
            capabilities = caps,
            label = buildLabel(facing, focal, jpeg),
        )
    }

    private fun resolveMaxVideo(map: StreamConfigurationMap): VideoSize? {
        val sizes = LinkedHashSet<Size>()
        map.getOutputSizes(MediaRecorder::class.java)?.forEach { sizes += it }
        map.getOutputSizes(SurfaceTexture::class.java)?.forEach { sizes += it }
        if (sizes.isEmpty()) return null

        val landscape = sizes.filter { it.width >= it.height && it.height >= 240 }
        if (landscape.isEmpty()) return null

        fun bestAt(height: Int): Size? = landscape
            .filter { it.height == height && it.width <= 4096 }
            .maxByOrNull { it.width.toLong() * it.height }

        val best = bestAt(2160) ?: bestAt(1080) ?: bestAt(720)
            ?: landscape.maxByOrNull { it.width.toLong() * it.height }

        return best?.let { VideoSize(it.width, it.height) }
    }

    private fun buildLabel(facing: Int, focal: Float, jpeg: Size): String {
        val side = if (facing == CameraCharacteristics.LENS_FACING_FRONT) "Depan" else "Belakang"
        val kind = when {
            jpeg.width <= 0 -> "kamera"
            jpeg.width >= 3900 -> "utama"
            jpeg.width >= 3100 -> "ultrawide"
            else -> "makro/depth"
        }
        val res = if (jpeg.width > 0) "${jpeg.width}x${jpeg.height}" else "-"
        return "$side $kind · ${"%.2f".format(focal)}mm · $res"
    }

    private fun largest(sizes: Array<Size>?): Size? =
        sizes?.maxByOrNull { it.width.toLong() * it.height }

    private fun parseFpsRanges(ranges: Array<Range<Int>>?): List<IntRange> =
        ranges?.map { it.lower..it.upper }?.distinct() ?: emptyList()

    private data class VideoSize(val width: Int, val height: Int)

    companion object {
        private const val TAG = "OneCamCaps"

        /** Preset AWB 2-8 (mode 1 = AUTO ditangani terpisah). */
        private val AWB_PRESET_LABELS = listOf(
            CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT to "Pijar",
            CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT to "Neon",
            CameraMetadata.CONTROL_AWB_MODE_WARM_FLUORESCENT to "Neon hangat",
            CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT to "Siang",
            CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to "Mendung",
            CameraMetadata.CONTROL_AWB_MODE_TWILIGHT to "Senja",
            CameraMetadata.CONTROL_AWB_MODE_SHADE to "Bayang",
        )
    }
}
