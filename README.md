# OneCam

Kamera Android untuk Xiaomi Redmi Note 13 4G NFC.

- Kotlin + Jetpack Compose Material 3
- minSdk 26, compileSdk/targetSdk 34, package `com.onecam.app`
- CameraX 1.4.1 (core, camera2, lifecycle, video, view, extensions) + Camera2 Interop

## Photo Mode

- Preview CameraX dibatasi maksimum 1920x1080 lewat `ResolutionSelector` +
  `ResolutionFilter`.
- Foto memakai `ResolutionSelector`: 4000x3000 (4:3) atau 4000x2256 (16:9)
  bila ukuran itu benar-benar ada di `StreamConfigurationMap`; jika tidak,
  fallback ke resolusi terbesar untuk rasio tersebut, lalu ke default CameraX.
- Chip lensa (0.6x / 1x / dst.) dihitung dari LENS_FACING + focal length +
  FOV horizontal, tanpa ID kamera hardcoded.
- Tap-to-focus dengan indikator animasi; AF hanya untuk lensa yang punya
  autofocus, lensa fixed-focus tetap mendapat metering AE.
- HDR: ekstensi CameraX `ExtensionMode.HDR` bila tersedia, fallback
  `CONTROL_MODE_USE_SCENE_MODE` + `CONTROL_SCENE_MODE_HDR` bila scene 18 ada
  di `CONTROL_AVAILABLE_SCENE_MODES`; tombol disembunyikan bila tidak ada.
- Flash OFF/AUTO/ON untuk lensa belakang (disembunyikan bila tanpa flash);
  kamera depan memakai screen flash (`ImageCapture.FLASH_MODE_SCREEN`).
- Timer 3/10 detik dengan hitung mundur; ketuk shutter lagi untuk membatalkan.
- Simpan ke MediaStore `Pictures/OneCam` (Android 10+) atau
  `Pictures/OneCam` + MediaScanner (Android 8-9).

## Video Mode

- `VideoCapture<Recorder>` + `Recorder` dengan kualitas dari
  `Recorder.getVideoCapabilities(cameraInfo).getSupportedQualities(DynamicRange.SDR)`.
  Daftar disaring ke maksimal FHD: UHD/4K tidak pernah ditampilkan.
- Resolusi label diambil dari `QualitySelector.getResolution`, jadi label sama
  dengan ukuran yang benar-benar direkam (1080p / 720p / 480p).
- FPS hanya 15 dan 30, diambil dari `CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES`.
  Rentang yang dipasang selalu rentang nyata dari device (bukan `Range(fps,fps)`
  karangan): prioritas `[fps,fps]`, lalu rentang berbatas atas `fps`, lalu
  rentang terketat yang memuat `fps`. Diterapkan lewat `setTargetFrameRate`
  plus `Camera2Interop.Extender(...)
  .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)`.
  Bila tidak ada rentang untuk nilai itu, opsi tidak muncul.
- Continuous autofocus (`CONTROL_AF_MODE_CONTINUOUS_VIDEO`) hanya dipasang pada
  lensa yang `supportsAutoFocus`; lensa fixed-focus tidak dipaksa AF.
- Stabilisasi selalu OFF (`setVideoStabilizationEnabled(false)`); device hanya
  melaporkan mode OFF, jadi tidak ada toggle palsu di UI.
- Preview mengikuti rasio stream rekaman selama mode video, sehingga framing
  yang tampak sama dengan hasil tersimpan.
- Rekaman memakai audio bila izin `RECORD_AUDIO` diberikan; tanpa izin video
  tetap direkam tanpa suara.
- Simpan ke MediaStore `Movies/OneCam` (Android 10+); Android 8-9 menulis file
  nyata di `Movies/OneCam` lalu mendaftarkannya lewat `MediaScannerConnection`.
- Indikator rekaman: titik merah + durasi `mm:ss` (timer lokal 500 ms) + label
  resolusi/FPS.
- Fallback bind video: bila kombinasi kualitas + FPS ditolak, FPS dilepas lalu
  kualitas diturunkan satu per satu.

## Build lokal

Prasyarat: JDK 17+, Android SDK platform 34 + build-tools 34.0.0.

```bash
export ANDROID_HOME=/path/to/android-sdk
./gradlew :app:assembleDebug
```

APK: `app/build/outputs/apk/debug/app-debug.apk` (debug-signed otomatis).

`local.properties` berisi `sdk.dir`; jangan commit (sudah di .gitignore).

## Struktur

```
app/src/main/java/com/onecam/app/
  MainActivity.kt                izin runtime + edge-to-edge
  camera/LensInfo.kt             model kapabilitas per lensa
  camera/CameraCapabilityRepository.kt  baca CameraCharacteristics, deteksi alias
  camera/CameraEngine.kt         binding CameraX, foto, HDR, flash, screen flash, rekam
  camera/VideoOptions.kt         saringan kualitas video (≤ FHD) + opsi FPS 15/30
  ui/CameraViewModel.kt          state UI + orkestrasi
  ui/OneCamScreen.kt             UI Compose
  ui/theme/Theme.kt              Material 3 theme
```

## Capability-first

Tidak ada ID kamera hardcoded. Lensa ditemukan lewat `LENS_FACING` + focal
length, lalu dipetakan ke ID publik. ID alias (5→0, 6→1) dideteksi dengan
membandingkan karakteristik inti dan disembunyikan dari pemilih lensa.

Setiap kontrol (flash, HDR, ukuran foto, fokus, video quality) diambil dari
`CameraCharacteristics` dan punya fallback otomatis bila tidak didukung.
