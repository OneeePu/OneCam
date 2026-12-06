package com.onecam.app.camera

import android.util.Size
import androidx.camera.core.CameraInfo
import androidx.camera.core.DynamicRange
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder

/** Satu pilihan resolusi video yang boleh tampil di UI. */
data class VideoQualityOption(
    val quality: Quality,
    val label: String,
    val width: Int,
    val height: Int,
)

/**
 * Pilihan video yang tersaring ke kapabilitas nyata device.
 *
 * 4K/UHD sengaja tidak pernah ditawarkan: permintaan produk adalah maksimal
 * FHD 1080p, dan menawarkan kualitas yang tidak stabil hanya menambah error.
 */
object VideoOptions {

    /** Urutan dari tertinggi ke terendah; UHD tidak ada di daftar ini. */
    private val allowedQualities = listOf(Quality.FHD, Quality.HD, Quality.SD)

    /**
     * Membaca `QualitySelector.getSupportedQualities` lalu menyaringnya ke
     * ≤ FHD. Resolusi diambil dari `QualitySelector.getResolution` supaya
     * label yang tampil sama dengan yang benar-benar direkam.
     */
    fun fromCameraInfo(info: CameraInfo): List<VideoQualityOption> {
        // API non-deprecated: baca langsung dari VideoCapabilities rekaman.
        val supported = runCatching {
            Recorder.getVideoCapabilities(info).getSupportedQualities(DynamicRange.SDR)
        }.getOrDefault(emptyList())

        return allowedQualities.mapNotNull { quality ->
            if (!supported.contains(quality)) return@mapNotNull null
            val size: Size = runCatching {
                QualitySelector.getResolution(info, quality)
            }.getOrNull() ?: return@mapNotNull null
            if (size.width <= 0 || size.height <= 0) return@mapNotNull null
            VideoQualityOption(
                quality = quality,
                label = labelFor(size),
                width = size.width,
                height = size.height,
            )
        }
    }

    /**
     * FPS yang boleh dipilih: hanya 15 dan 30, dan hanya bila rentang AE
     * device memuat nilai itu. Urut menurun agar default jatuh ke 30.
     */
    fun fpsOptions(fpsRanges: List<IntRange>): List<Int> =
        // Batas atas rentang dipakai sebagai arti "pilih fps ini": rentang
        // [15,30] berarti kamera memilih 15-30, bukan jaminan 30.
        listOf(30, 15).filter { fps -> fpsRanges.any { it.last == fps } }

    /**
     * Rentang AE yang benar-benar terdaftar di device untuk [fps].
     *
     * `CONTROL_AE_TARGET_FPS_RANGE` harus persis salah satu rentang yang
     * dilaporkan `CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES`; mengarang
     * `Range(fps, fps)` bisa ditolak kamera. Prioritas: rentang tetap
     * (fps,fps), lalu rentang dengan batas atas fps, lalu rentang terketat
     * yang memuat fps.
     */
    fun fpsRangeFor(fpsRanges: List<IntRange>, fps: Int): IntRange? {
        fpsRanges.firstOrNull { it.first == fps && it.last == fps }?.let { return it }
        fpsRanges.filter { it.last == fps && it.first <= fps }
            .minByOrNull { it.last - it.first }
            ?.let { return it }
        return fpsRanges.filter { fps in it }.minByOrNull { it.last - it.first }
    }

    private fun labelFor(size: Size): String = when {
        size.height >= 1080 -> "1080p"
        size.height >= 720 -> "720p"
        size.height >= 480 -> "480p"
        else -> "${size.height}p"
    }
}
