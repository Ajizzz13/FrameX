# FrameX Innovation Roadmap

Dokumen ini merangkum ide inovasi teknis, hasil pengamatan perangkat nyata, dan arah arsitektur tiga tingkat untuk membawa FrameX melampaui perekam layar Android konvensional, baik untuk pengguna non-root, pengguna Shizuku, maupun pengguna root.

---

## 1. Konteks & Temuan Baseline (MT6789 / Helio G99 / Mali-G57 MC2)

Hasil pantauan selama perekaman gameplay ~3 menit 11 detik (`framex_mon.log`, sambil memutar musik latar):

- **CPU `io.framex.app`**: Rata-rata ~31% dari 1 core (<4% dari total 8 core `800%`), rentang normal 22% sampai 47% (puncak sesaat 56.8%). Turun ke 0.0% saat berhenti.
- **RAM `io.framex.app`**: Stabil di 168 sampai 173 MB tanpa kebocoran memori.
- **Audio sistem (`audioserver` + `android.hardware.audio.service.mediatek`)**:
  - Total saat game + rekam + musik latar: ~75% sampai 114% dari 1 core.
  - Baseline musik latar setelah rekam berhenti: ~39% dari 1 core.
  - Tambahan beban akibat game + capture audio (internal & mic): ~35% sampai 75% dari 1 core.
- **Komponen video & compositor**:
  - `surfaceflinger`: 32% sampai 88% dari 1 core.
  - `android.hardware.media.c2@1.2-mediatek`: 24% sampai 60% dari 1 core (0.0% saat berhenti).
  - `android.hardware.graphics.composer@2.3-service`: 10% sampai 25% dari 1 core.
- **Clock & suhu**: CPU 2.0/2.2 GHz, GPU 1.1 GHz (`Index: 0`) selama main lalu turun ke 390 MHz saat berhenti. Suhu baterai stabil 34 C sampai 36 C (tidak ada thermal throttling).
- **Memori sistem**: `RAM Avail` turun dari ~3.0 GB ke 1.3 sampai 1.7 GB saat main dan kembali ke ~2.65 GB saat berhenti; `Swap Used` stabil 2.0 sampai 2.3 GB.
- **Akar delay scroll saat merekam**: Saat `VirtualDisplay` aktif, `hwcomposer` dan `SurfaceFlinger` pada MT6789 jatuh ke *client composition* di GPU (`usesClientComposition=true`). Encoder hardware (`c2@`) sendiri terpisah dari GPU Mali.
- **Catatan stabilitas kernel**: Crash `ramoops` sebelumnya (`mali_kbase_mt6789` / `system_heap_unmap_dma_buf` NULL pointer di thread `RenderEngine`) terjadi di bawah tekanan memori/swap tinggi (~5 GB swap). Artinya stabilitas buffer GPU dan pengelolaan tekanan memori tetap menjadi prioritas penting.

---

## 2. Pelajaran dari ARMSX2 & MaliSX2 (dan Batasannya untuk Screen Recorder)

- **Fakta teknis MaliSX2**: Proyek open-source `MaliSX2` membuktikan bahwa driver Vulkan *userspace* custom (berbasis Mesa PanVK) dapat berkomunikasi langsung dengan `/dev/mali0` (`mali_kbase` UAPI) tanpa harus memodifikasi kernel.
- **Perbedaan domain**:
  - Pada emulator **ARMSX2**, frame 3D dirender di dalam proses emulator itu sendiri sehingga mengganti driver Vulkan langsung mempercepat rendering.
  - Pada **FrameX**, gambar dirender oleh game menggunakan driver sistem dan diserahkan melalui `SurfaceFlinger` -> `VirtualDisplay` -> encoder hardware (`c2@1.2-mediatek`). Menaruh MaliSX2 di dalam FrameX tidak akan mempercepat rendering game atau chip encoder hardware.
- **Peluang sebenarnya untuk FrameX**:
  - Mengganti **jalur pengambilan frame** (seperti prinsip "bypass jalur lambat sistem"), bukan sekadar memangkas micro-overhead.
  - Memanfaatkan pipeline Vulkan compute opsional di dalam FrameX untuk pemrosesan gambar ringan (downscale, HDR-to-SDR, frame blending), di mana eksperimen driver *userspace* custom (misal MaliSX2 / Turnip) baru relevan jika beban shader aktif.

---

## 3. Arsitektur 3 Tingkat (Satu APK, Adaptif)

FrameX dirancang berjalan otomatis dalam 3 tier sesuai kapabilitas perangkat pengguna:

| Tier | Kebutuhan | Fokus Utama |
| :--- | :--- | :--- |
| **Standard** | Non-root (APK murni) | Zero-GC native pipeline, smart frame pacing, Vulkan compute opsional, adaptive thermal/memory guard, instant replay hemat RAM. |
| **Enhanced** | Non-root + Shizuku (`shell` UID 2000) | Tanpa popup izin, jalur capture ala `scrcpy`, audio internal lebih luas, whitelist Doze, HUD FPS asli dari `SurfaceFlinger`. |
| **Turbo** | Root (Magisk / KernelSU / APatch) | Zygisk swapchain capture (hilangkan `VirtualDisplay`), zero-copy shared memory audio tap, bypass `ALLOW_CAPTURE_BY_NONE` penuh, tuning `cpuset`. |

---

## 4. Rincian Inovasi per Tier

### A. Tier 1: Standard (APK Murni, Non-Root)

1. **Pipeline 100% Native Zero-GC (`AMediaCodec` NDK + Rust + Oboe)**
   - Memindahkan seluruh kontrol encoder video dan AAC dari Kotlin/Java ke C++/Rust NDK (`AMediaCodec`).
   - Melanjutkan fondasi optimasi yang sudah ada (Rust `opt-level = 3`, SIMD `AudioMixer`, decoupled mixer lock, push Oboe langsung ke Rust, direct offset-aware buffer submission).
   - Tujuan: thread perekam nyaris bebas *GC pause* dan jitter saat RAM perangkat sedang sempit.

2. **Vulkan Compute Pipeline Opsional (Zero-Copy `AHardwareBuffer`)**
   - Jalur shader opsional (hanya aktif jika fitur dipilih agar mode pass-through tetap paling hemat):
     - **Sharp Downscale**: Downscale berkualitas tinggi (misal 1080p/2460 ke 720p) tanpa terlihat buram seperti scaler default.
     - **HDR-to-SDR Tone Mapping**: Warna rekaman tetap akurat pada konten HDR.
     - **Smart Frame Pacing & Motion Smoothing**: Konversi 120Hz/90Hz ke 60fps yang mulus tanpa *judder* melalui pemilihan frame berbasis VSync atau blending ringan.
   - Catatan eksperimen: driver Vulkan *userspace* custom (misal MaliSX2 untuk Mali, Turnip untuk Adreno) dapat diuji khusus untuk pass compute ini bila lebih efisien dari driver stok.

3. **Adaptive Thermal, Memory-Pressure & Static-Scene Guard**
   - Memantau `PowerManager.getThermalHeadroom()` dan `ActivityManager.MemoryInfo` (API publik non-root).
   - Menyesuaikan bitrate, buffer pool, dan interval polling secara proaktif saat suhu naik atau memori menipis untuk mencegah frame drop maupun crash akibat tekanan memori tinggi.
   - **Static-Frame Suppression**: Menekan bitrate saat layar diam (lobi, menu, layar jeda) dan langsung menaikkan kembali saat adegan bergerak cepat.

4. **Hybrid Instant Replay (ShadowPlay) Hemat RAM**
   - Mengembangkan `RingBuffer` Rust yang sudah ada menjadi replay 30 sampai 120 detik yang sadar keyframe (*keyframe-aware*) dan nyaris nol alokasi ulang.
   - Memungkinkan penyimpanan momen penting secara instan tanpa overhead penulisan disk terus-menerus.

5. **Isolasi Proses Service Perekam (`:recorder` + IPC, Rencana Pasca-v1.0)**
   - Saat ini `RecordingService` sudah berjalan mandiri sebagai foreground service dan Compose berhenti melakukan recomposition saat `MainActivity` ditutup (`onStop()`).
   - Untuk melepas seluruh heap proses UI Kotlin/Compose saat rekaman berjalan di latar belakang, `RecordingService` dapat dipindah ke proses terpisah (`android:process=":recorder"`).
   - Catatan implementasi: membutuhkan penggantian state in-memory `RecorderRepository` (`StateFlow`) dengan jalur IPC (`Messenger` atau `AIDL`) antara proses UI dan `:recorder`, sementara mayoritas RSS (~110 MB SHR) tetap berasal dari shared library sistem dan buffer native codec/Rust.

---

### B. Tier 2: Enhanced (Non-Root + Shizuku)

Memanfaatkan `UserService` Shizuku berhak `shell` (UID 2000), tanpa memodifikasi partisi sistem:

1. **Perekaman Sekali Klik Tanpa Popup `MediaProjection`**
   - Mengizinkan `appops set io.framex.app PROJECT_MEDIA allow` atau menggunakan jalur virtual display konteks `shell` (`SurfaceControl` / `DisplayManager`, pola `scrcpy`).
   - Menghilangkan dialog konfirmasi berulang di Android 14+ serta mengurangi risiko token kedaluwarsa saat rotasi layar.

2. **Audio Internal Lebih Luas (Izin `CAPTURE_AUDIO_OUTPUT` Konteks `shell`)**
   - Menangkap audio internal dari aplikasi/game yang membatasi `AudioPlaybackCapture` reguler.
   - Perlu pengujian kompatibilitas per versi Android (khususnya Android 13+) agar audio tetap terdengar normal di speaker/headset sambil direkam.

3. **HUD FPS Game Asli**
   - Membaca statistik frame nyata dari `dumpsys SurfaceFlinger` / `gfxinfo` melalui Shizuku alih-alih mengandalkan `Choreographer` yang hanya membaca FPS UI aplikasi perekam sendiri.

4. **Perlindungan Proses Background**
   - Memasukkan FrameX ke whitelist Doze (`dumpsys deviceidle whitelist +io.framex.app`) dan penyesuaian prioritas proses yang diizinkan konteks `shell` agar tidak mudah dibunuh sistem saat game berat.

**Batasan jujur Tier 2**: Tanpa root, tidak bisa melakukan *in-process swapchain hook*. `VirtualDisplay` tetap diperlukan, sehingga fallback *client composition* di HWC/Mali (seperti pada MT6789) masih mungkin terjadi.

---

### C. Tier 3: Turbo (Root / Magisk / KernelSU / APatch)

Terobosan tingkat sistem yang setara dengan "momen ARMSX2" untuk screen recorder Android:

1. **In-Game Zero-Overhead Swapchain Hook via Zygisk (OBS Game Capture Versi Android)**
   - **Masalah yang diselesaikan**: Menghilangkan ketergantungan pada `VirtualDisplay` yang memaksa `SurfaceFlinger` dan HWC masuk ke *client composition* (sumber utama delay scroll dan beban `surfaceflinger` tinggi).
   - **Mekanisme**: Modul Zygisk ringan melakukan tap langsung pada `eglSwapBuffers` / `vkQueuePresentKHR` (atau `BufferQueue::queueBuffer`) di dalam proses game target, lalu mengirim buffer GPU secara zero-copy (`AHardwareBuffer` / DMA-BUF) langsung ke hardware encoder.
   - **Manfaat**:
     - `hwcomposer` tetap pada *device composition* murni.
     - Beban `surfaceflinger` dan delay UI turun drastis saat merekam game.
     - Hasil rekaman bersih dari notifikasi, overlay tombol rekam, atau UI sistem.
   - **Risiko & mitigasi**: Wajib bersifat *opt-in* per aplikasi (whitelist manual) karena sebagian game kompetitif online memiliki anti-cheat yang sensitif terhadap hook grafis. Fallback otomatis ke mode Shizuku/Standard bila tidak diaktifkan atau gagal hook.

2. **Zero-Copy Shared Memory Audio Tap**
   - Mengurangi overhead IPC berlapis dari `AudioRecord` + `AudioPlaybackCapture` yang membebani `audioserver` dan HAL audio MediaTek.
   - Daemon root mengalirkan PCM langsung lewat *shared memory* (`memfd` / ring buffer lock-free) ke mesin Rust FrameX.
   - Menangani izin `CAPTURE_AUDIO_OUTPUT` penuh (bypass `ALLOW_CAPTURE_BY_NONE`) dan meningkatkan stabilitas saat merekam bersamaan dengan voice chat game.

3. **Modul `priv-app` & Kontrol Penjadwalan Sistem**
   - Alternatif ringan sebelum Zygisk penuh: modul Magisk/KernelSU yang memberi izin sistem `CAPTURE_AUDIO_OUTPUT` dan mengatur `cpuset` / `renice` agar thread encoder serta audio mixer tidak berebut core dengan thread utama game atau `kswapd0`.
   - Opsi bypass `FLAG_SECURE` hanya bila diperlukan dan diaktifkan eksplisit oleh pengguna.

---

## 5. Prioritas Implementasi yang Disarankan

1. **Tahap 1 (Pondasi Non-Root)**: Pindahkan kontrol video/audio `MediaCodec` ke NDK (`AMediaCodec`), tambahkan `Adaptive Thermal/Memory Guard`, dan rapikan mode `Instant Replay` berbasis `RingBuffer` Rust.
2. **Tahap 2 (Integrasi Shizuku)**: Tambah modul `Shizuku` opsional untuk auto-grant `PROJECT_MEDIA`, jalur capture `shell` (`SurfaceControl`/`DisplayManager`), whitelist Doze, HUD FPS asli, dan uji audio internal `CAPTURE_AUDIO_OUTPUT`.
3. **Tahap 3 (Kualitas Visual Opsional)**: Tambahkan pass Vulkan compute opsional (sharp downscale, HDR-to-SDR, frame pacing 120Hz ke 60fps) + uji eksperimental driver *userspace* custom.
4. **Tahap 4 (Modul Root & Zygisk)**: Mulai dari modul root ringan (`priv-app` audio + `cpuset`/`renice`), lalu riset prototipe `Zygisk Swapchain Capture` (opt-in per game offline/single-player terlebih dahulu) dan `memfd` audio tap.

---

## 6. Prinsip Desain & Keamanan

- **Opt-in & Fail-safe**: Semua fitur eksperimental (hook Zygisk, Vulkan compute, custom driver) wajib nonaktif secara default dengan fallback otomatis ke mode standar.
- **Anti-Cheat Awareness**: Hook grafis dalam proses game harus jelas ditandai untuk tidak dipakai pada game online ber-anti-cheat ketat.
- **Stabilitas Memori**: Hindari alokasi buffer GPU berulang di jalur hot loop dan selalu pantau tekanan memori agar tidak memicu bug kernel vendor seperti panic `mali_kbase`/`system_heap`.
- **Zero-Copy Prioritas Utama**: Setiap perpindahan frame video maupun audio sebisa mungkin menghindari salin CPU berlapis.
