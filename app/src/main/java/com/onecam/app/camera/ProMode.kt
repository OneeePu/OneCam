package com.onecam.app.camera

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.RggbChannelVector
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

/** Satu preset white balance yang benar-benar dilaporkan kamera. */
data class AwbPreset(val mode: Int, val label: String)

/**
 * Semua batas slider Pro yang dibaca dari [CameraCharacteristics].
 *
 * [isoDisabledReason], [shutterDisabledReason], dan seterusnya berisi null bila
 * kontrol didukung, atau alasan singkat yang ditampilkan di UI saat kontrol
 * harus dinonaktifkan. Tidak ada kontrol yang "tampil aktif" padahal tidak
 * didukung device.
 */
data class ProModeCaps(
    val hardwareLevel: Int,
    val capabilitySummary: String,
    val isoMin: Int,
    val isoMax: Int,
    val exposureMinNs: Long,
    val exposureMaxNs: Long,
    val maxFrameDurationNs: Long,
    val focusMaxDioptre: Float,
    val evMinIndex: Int,
    val evMaxIndex: Int,
    val evStep: Float,
    val awbPresets: List<AwbPreset>,
    val isoDisabledReason: String?,
    val shutterDisabledReason: String?,
    val focusDisabledReason: String?,
    val kelvinDisabledReason: String?,
    val evDisabledReason: String?,
) {
    val supportsIso: Boolean get() = isoDisabledReason == null
    val supportsShutter: Boolean get() = shutterDisabledReason == null
    val supportsFocus: Boolean get() = focusDisabledReason == null
    val supportsKelvin: Boolean get() = kelvinDisabledReason == null
    val supportsEv: Boolean get() = evDisabledReason == null

    /** Rentang EV efektif untuk UI, sudah dijepit ke ±4 EV. */
    val evMin: Float get() = (evMinIndex * evStep).coerceAtLeast(-4f)
    val evMax: Float get() = (evMaxIndex * evStep).coerceAtMost(4f)

    val hardwareLevelLabel: String
        get() = when (hardwareLevel) {
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
            else -> "LEVEL $hardwareLevel"
        }

    /** ISO awal bila belum ada hasil sensor: ISO 100 bila masuk rentang. */
    fun defaultIso(): Int = when {
        isoMax <= isoMin -> isoMin
        isoMin <= 100 && 100 <= isoMax -> 100
        else -> (isoMin + isoMax) / 2
    }

    /**
     * Shutter awal bila belum ada hasil sensor: 1/30 s bila masuk rentang,
     * lalu titik tengah geometris sebagai cadangan. Titik tengah aritmetika
     * akan menghasilkan 1/20 s di device ini sehingga preview terlalu terang.
     */
    fun defaultShutterNs(): Long {
        if (exposureMaxNs <= exposureMinNs || exposureMinNs <= 0L) return exposureMinNs
        val oneThirtieth = 1_000_000_000L / 30L
        if (oneThirtieth in exposureMinNs..exposureMaxNs) return oneThirtieth
        val mid = sqrt(exposureMinNs.toDouble() * exposureMaxNs.toDouble())
        return mid.roundToLong().coerceIn(exposureMinNs, exposureMaxNs)
    }
}

/**
 * Nilai Pro yang sedang diminta UI. Dikirim ke engine dan diterjemahkan
 * menjadi `CaptureRequestOptions` (tanpa rebind).
 */
data class ProSettings(
    val enabled: Boolean,
    val isoManual: Boolean = false,
    val iso: Int = 0,
    val shutterManual: Boolean = false,
    val shutterNs: Long = 0L,
    val focusManual: Boolean = false,
    val focusDioptre: Float = 0f,
    val awbMode: Int = CameraMetadata.CONTROL_AWB_MODE_AUTO,
    val kelvinManual: Boolean = false,
    val kelvin: Int = 5000,
    val ev: Float = 0f,
)

/**
 * Nilai terakhir yang dilaporkan sensor. Dipakai untuk menyemai slider saat
 * pertama kali masuk Pro, sehingga preview tidak meloncat.
 */
data class ProSnapshot(
    val sensitivity: Int?,
    val exposureNs: Long?,
    val focusDioptre: Float?,
)

/** Format nilai Pro + pemetaan slider logaritmik untuk shutter. */
object ProFormat {

    fun exposureLabel(ns: Long): String {
        if (ns <= 0L) return "-"
        if (ns < 1_000_000_000L) {
            val denominator = (1_000_000_000.0 / ns).roundToInt().coerceAtLeast(1)
            return "1/$denominator s"
        }
        val seconds = ns / 1_000_000_000.0
        return if (seconds < 10.0) {
            String.format(Locale.US, "%.1f s", seconds)
        } else {
            String.format(Locale.US, "%.0f s", seconds)
        }
    }

    /** Label fokus manual; nilainya perkiraan karena dioptri bukan jarak linier. */
    fun focusLabel(dioptre: Float): String {
        if (dioptre <= 0.01f) return "∞"
        val meters = 1f / dioptre
        return if (meters >= 1f) {
            String.format(Locale.US, "≈%.1f m", meters)
        } else {
            String.format(Locale.US, "≈%.0f cm", meters * 100f)
        }
    }

    fun evLabel(ev: Float): String = String.format(Locale.US, "%+.1f EV", ev)

    fun kelvinLabel(kelvin: Int): String = "$kelvin K"

    /** Shutter -> posisi slider 0..1 pada skala logaritmik. */
    fun shutterSlider(ns: Long, minNs: Long, maxNs: Long): Float {
        if (minNs <= 0L || maxNs <= minNs) return 0f
        val clamped = ns.coerceIn(minNs, maxNs)
        val lo = ln(minNs.toDouble())
        val hi = ln(maxNs.toDouble())
        return ((ln(clamped.toDouble()) - lo) / (hi - lo)).toFloat().coerceIn(0f, 1f)
    }

    /** Posisi slider logaritmik -> nilai shutter dalam nanodetik. */
    fun sliderShutter(value: Float, minNs: Long, maxNs: Long): Long {
        if (minNs <= 0L || maxNs <= minNs) return minNs
        val lo = ln(minNs.toDouble())
        val hi = ln(maxNs.toDouble())
        val ns = exp(lo + (hi - lo) * value.coerceIn(0f, 1f).toDouble())
        return ns.roundToLong().coerceIn(minNs, maxNs)
    }

    fun isoLabel(iso: Int): String = iso.toString()
}

/**
 * Perkiraan warna blackbody (Tanner Helland) dan konversi ke
 * `COLOR_CORRECTION_GAINS`.
 *
 * Kamera tidak melaporkan Kelvin langsung; nilai yang dipakai adalah
 * perkiraan. Gain dihitung relatif terhadap 5000 K supaya nilai netral
 * mendekati hasil auto white balance: K lebih rendah membuat gambar lebih
 * dingin, K lebih tinggi membuat lebih hangat (semantik white balance).
 */
object KelvinGains {

    private const val REFERENCE_KELVIN = 5000f

    fun gainsFor(base: RggbChannelVector, kelvin: Int): RggbChannelVector {
        val reference = correctionGains(REFERENCE_KELVIN)
        val current = correctionGains(kelvin.toFloat().coerceIn(2000f, 12000f))
        val red = (base.red * (current[0] / reference[0])).coerceIn(0.05f, 16f)
        val blue = (base.blue * (current[2] / reference[2])).coerceIn(0.05f, 16f)
        return RggbChannelVector(red, base.greenEven, base.greenOdd, blue)
    }

    /** Koreksi gain ternormalisasi hijau=1 untuk illuminant pada suhu [kelvin]. */
    private fun correctionGains(kelvin: Float): FloatArray {
        val rgb = blackbodyRgb(kelvin)
        val green = rgb[1].coerceAtLeast(1f)
        return floatArrayOf(green / rgb[0], 1f, green / rgb[2])
    }

    /** Aproksimasi warna blackbody dalam 0..255. */
    private fun blackbodyRgb(kelvin: Float): FloatArray {
        val t = (kelvin / 100f).coerceIn(10f, 400f)
        val red: Float
        val green: Float
        val blue: Float
        if (t <= 66f) {
            red = 255f
            green = 99.4708025861f * ln(t) - 161.1195681661f
            blue = if (t <= 19f) {
                0f
            } else {
                138.5177312231f * ln(t - 10f) - 305.0447927307f
            }
        } else {
            red = 329.698727446f * (t - 60f).pow(-0.1332047592f)
            green = 288.1221695283f * (t - 60f).pow(-0.0755148492f)
            blue = 255f
        }
        return floatArrayOf(
            red.coerceIn(1f, 255f),
            green.coerceIn(1f, 255f),
            blue.coerceIn(1f, 255f),
        )
    }
}
