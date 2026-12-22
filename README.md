# Dailymotion Downloader (Android)

Aplikasi Android untuk mengunduh video **Dailymotion** dan serial **Deep Drama** (`deep-drama.net`) dan menyimpannya sebagai file **MP4 standar** yang dapat diputar di Google Photos, pemutar bawaan ponsel, VLC, MPV, dan browser.

Tidak memerlukan ffmpeg, yt-dlp, atau alat eksternal. Penggabungan segmen HLS dan remux MP4 (H.264/HEVC + AAC/HE-AAC) dilakukan sepenuhnya di dalam aplikasi (Kotlin).

## Fitur

- Mendukung tautan Dailymotion (`/video/{id}`, `/embed/video/{id}`, `dai.ly/{id}`, atau ID video), halaman episode Deep Drama (`https://www.deep-drama.net/e/...`), dan halaman serial Deep Drama (daftar **Episodes** dengan **checkbox**; centang satu atau beberapa episode untuk diunduh sekaligus secara berurutan).
- Menampilkan judul, durasi, thumbnail, deskripsi, dan daftar kualitas.
- Mengunduh segmen HLS secara paralel dengan urutan penulisan yang terjaga, percobaan ulang otomatis, progres, kecepatan, dan perkiraan waktu selesai.
- Remux fMP4 (Dailymotion) dan MPEG-TS (Deep Drama) menjadi MP4 biasa (`ftyp` + `mdat` + `moov`) tanpa encode ulang, termasuk video **HEVC/H.265** dan audio **HE-AAC**.
- **Pause/Resume** selama unduhan dan **tetap berjalan saat aplikasi diminimalkan atau layar mati** melalui foreground service dengan notifikasi (Pause/Resume/Cancel). Pause/Resume/Cancel berlaku untuk seluruh antrean episode.
- Nama file otomatis dari judul video: `Judul [id].mp4`. Untuk episode serial: `Judul Serial - Episode 01.mp4` (nomor episode sudah ada di judul, tanpa akhiran ID).
- **Setiap unduhan membuat subfolder baru** di folder tujuan, dinamai dari judul video (unduhan tunggal/episode) atau judul serial (unduhan beberapa episode sekaligus). Jika nama folder sudah dipakai, aplikasi memakai `Judul (2)`, `Judul (3)`, dst. sehingga file antar-unduhan tidak pernah tercampur. Contoh: `Movies/Dailymotion/Judul Video/Judul Video [id].mp4`.
- Folder tujuan (termasuk folder publik lewat Storage Access Framework), opsi remux, dan opsi buka video setelah selesai dapat diatur dan disimpan.
- Tema gelap yang menyesuaikan tampilan Windows/desktop.

## Cara pakai

1. Tempel tautan Dailymotion atau Deep Drama di kolom **Video URL**, lalu tekan **Fetch info**.
2. Untuk halaman serial Deep Drama, centang episode yang ingin diunduh di daftar **Episodes** (bisa lebih dari satu, atau **Select all**). Kualitas yang dipilih berlaku untuk semua episode yang dicentang; aplikasi mencocokkan varian dengan tinggi resolusi yang sama pada setiap episode.
3. Pilih kualitas di daftar **Quality**.
4. Tentukan folder simpan bila perlu.
5. Biarkan **Remux to standard MP4** tercentang agar hasilnya MP4 standar.
6. Tekan **Download**. Episode yang dicentang diunduh berurutan; antrean dapat dijeda/dilanjutkan/dibatalkan dari aplikasi atau dari notifikasi.
7. Setelah selesai, buka video dari dialog hasil atau dari folder tujuan. Setiap unduhan disimpan di subfolder baru bernama judul video/serial; untuk beberapa episode, dialog menampilkan jumlah dan daftar file yang tersimpan.

## Build

Prasyarat: JDK 21 dan Android SDK (compileSdk 37) yang sudah dikonfigurasi di `local.properties`.

```powershell
$env:JAVA_HOME = "C:\Program Files\Java\jdk-21"
cd C:\Users\Administrator\DailymotionDownloaderAndroid
.\gradlew.bat :app:assembleDebug :app:assembleRelease
```

APK rilis ditandatangani dengan `release-keystore.jks` (konfigurasi di `keystore.properties`). Simpan keystore tersebut: kunci yang sama diperlukan untuk memperbarui aplikasi yang sudah terpasang.

Unit test (tanpa jaringan):

```powershell
.\gradlew.bat :app:testDebugUnitTest
```

## Catatan teknis

### Dailymotion

- Metadata diambil dari endpoint publik `https://www.dailymotion.com/player/metadata/video/{id}`; master playlist HLS dibaca untuk mendapatkan varian kualitas.
- CDN Dailymotion dilindungi Cloudflare. Aplikasi mengirim header bergaya browser, memprioritaskan IPv4, dan memakai beberapa profil permintaan (HTTP/1.1 + Origin, tanpa Origin, HTTP/2, HTTP/2 + Referer root) bila CDN membalas `HTTP 403`.
- Segmen fMP4 (`init.mp4` + `*.m4s`) digabung ke file sementara lalu di-remux oleh `remux/Fmp4Remuxer.kt`.

### Deep Drama

Dua tata letak halaman didukung:

- **Episode tunggal** (`window.ddHls`): endpoint token ditukar menjadi master playlist HLS sementara (berlaku sekitar 6 jam) yang diproksikan oleh `deep-drama.net`. Segmennya berupa MPEG-TS H.264/AAC di CDN Rumble, diunduh melalui URL proxy Deep Drama.
- **Serial** (`window.ddEps`): halaman berisi konfigurasi episode (`cloud`, `url`, `count`, `total`). Daftar episode JSON (`title` + `episodes[{n,d,src}]`) diambil dari endpoint `cloud` terlebih dahulu, lalu `url` sebagai cadangan. Setiap episode sudah berisi durasi dan URL master playlist HLS langsung di CDN video (`v-mps.crazymaplestudios.com`). Episode 1 dimuat saat **Fetch info** untuk mengisi daftar kualitas; semua episode ditampilkan sebagai checkbox. Saat **Download** ditekan, aplikasi menyiapkan setiap episode yang dicentang (mengambil master playlist-nya), mencocokkan kualitas dengan resolusi yang dipilih, lalu menjalankan antrean di foreground service. Page URL tetap dipakai sebagai `Referer`.
- Master serial berisi 3 varian vertikal (1080×1920 3 Mbps, 720×1280 1,5 Mbps, 540×960 0,9 Mbps) dengan `CODECS="mp4a.40.05,hvc1..."`. Segmennya MPEG-TS 5 detik berisi video **HEVC Main 8-bit** dan audio **HE-AAC v1**.
- Endpoint token/master/varian/halaman Deep Drama menolak `Origin` asing dan permintaan dengan `Sec-Fetch-Site: cross-site` (HTTP 403). Karena itu `Origin` hanya dikirim ke host Dailymotion, dan `Sec-Fetch-Site` mengikuti host Referer (`same-origin` untuk `deep-drama.net`). Permintaan daftar episode JSON maupun segmen CDN memakai `cross-site` dengan `Referer` halaman.
- Segmen TS digabung lalu di-remux oleh `remux/TsRemuxer.kt`:
  - PAT/PMT dibaca untuk menemukan PID video/audio dan `stream_type` HEVC (`0x24`) atau H.264 (`0x1B`).
  - PES diurai; PTS/DTS video dan audio dipertahankan. H.264 memakai NAL AVCC; HEVC memakai NAL panjang 4 byte dan **mempertahankan VPS/SPS/PPS di dalam bitstream** karena penyedia mengganti PPS di batas segmen.
  - Sample entry HEVC ditulis sebagai `hev1` dengan `hvcC` (`array_completeness=0`) sehingga perubahan parameter set di tengah episode tetap terbaca pemutar.
  - ADTS AAC diubah menjadi raw AAC. Jika playlist menyebut `mp4a.40.05`/`mp4a.40.29` (atau tanpa `CODECS`, laju ADTS rendah), audio ditulis sebagai **HE-AAC** dengan AudioSpecificConfig eksplisit (SBR, laju output 2×, 2048 sampel/frame); `mp4a.40.2` tetap AAC-LC biasa.
  - `remux/Mp4Writer.kt` menulis edit list berbasis **PTS** (bukan DTS) dan komposisi B-frame, sehingga audio dan video tetap sinkron dan tidak ada frame terakhir yang hilang.
- Durasi episode serial diambil dari daftar episode; durasi episode tunggal diambil dari playlist varian terkecil.

## Batasan

- Video yang didukung: **H.264** dan **HEVC/H.265 Main 8-bit**; audio **AAC-LC** dan **HE-AAC v1**. Audio non-AAC (mis. AC-3/EC-3/Opus), video 10-bit, stream terenkripsi (AES-128/SAMPLE-AES), dan live stream tidak didukung.
- Muxer MP4 bawaan mendukung file hingga **4 GB** (memakai `mdat` 64-bit di atas 2 GB). Episode serial berdurasi 4–5 menit biasanya sekitar **25 MB (720p)** sampai **100 MB (1080p)**. Video tunggal 1080p berdurasi panjang (sekitar 100 menit) dapat mencapai **~2,25 GB**, sehingga saat remux dibutuhkan ruang kosong sekitar dua kali ukuran file.
- Jika remux gagal, file tetap disimpan: fMP4 menjadi MP4 terfragmentasi, sedangkan TS disimpan sebagai `.ts` dengan peringatan. Keduanya dapat diputar di VLC/MPV.
- Jika satu episode gagal (mis. tautan kedaluwarsa), episode lain yang dicentang tetap diunduh dan kegagalan dilaporkan di dialog hasil. Jika semua episode gagal, unduhan ditandai gagal.
- Pause/Resume hanya berlaku selama proses aplikasi masih hidup. Jika proses dihentikan paksa, unduhan yang belum selesai akan dibuang; mulai ulang unduhan.
- Tautan HLS Deep Drama kedaluwarsa sekitar 6 jam. Jika muncul pesan tautan kedaluwarsa, tekan **Fetch info** lagi lalu ulangi unduhan.
- Pemutaran HEVC bergantung pada dukungan decoder perangkat. Sebagian besar ponsel Android modern mendukung HEVC Main 8-bit; jika pemutar bawaan tidak dapat memutar, gunakan VLC atau MPV.
- Pada Android 10+, video tidak dapat dibuka otomatis dari latar belakang; notifikasi selesai tetap muncul dan video dapat dibuka dari aplikasi.
- Gunakan hanya untuk video yang boleh Anda unduh dan ikuti Ketentuan Layanan situs serta hak cipta pemilik konten.

## Struktur proyek

```
DailymotionDownloaderAndroid/
├─ app/src/main/java/com/dailymotiondownloader/android/
│  ├─ MainActivity.kt / MainViewModel.kt     Antarmuka Compose dan state aplikasi
│  ├─ data/
│  │  ├─ DailymotionClient.kt                Metadata, transport HTTP, header per host
│  │  ├─ DeepDramaClient.kt                  Resolver halaman/episode/serial/token/master Deep Drama
│  │  ├─ HlsPlaylist.kt                      Parser master/media playlist HLS
│  │  ├─ DownloadService.kt                  Unduhan progressive & HLS, pause, remux
│  │  ├─ DownloadJob.kt                      Antrean unduhan (serialisasi job + pencocokan kualitas)
│  │  ├─ DownloadFolders.kt                  Aturan nama subfolder per unduhan
│  │  ├─ DownloadSession.kt                  State unduhan lintas proses
│  │  ├─ OutputPublisher.kt                  Penyimpanan ke folder SAF/publik
│  │  ├─ Models.kt                           Model data & progres
│  │  └─ AppSettings.kt                      Penyimpanan pengaturan
│  ├─ remux/
│  │  ├─ Fmp4Remuxer.kt                      Pembaca fMP4 (init + moof/mdat)
│  │  ├─ TsRemuxer.kt                        Pembaca MPEG-TS (H.264/HEVC) + ADTS AAC/HE-AAC
│  │  ├─ Mp4Writer.kt                        Penulis MP4 (mdat 32/64-bit, moov, edit list, hvcC/avcC)
│  │  ├─ Mp4Builder.kt                       Penulis box ISO BMFF
│  │  ├─ H264Sps.kt                          Parser dimensi SPS H.264
│  │  └─ HevcSps.kt                          Parser SPS HEVC & profil untuk hvcC
│  ├─ service/DownloadForegroundService.kt   Foreground service, notifikasi, wakelock
│  └─ ui/MainScreen.kt / Theme.kt            UI Compose dan tema
├─ app/src/test/                             Unit test JVM (parser, header, remux H.264 & HEVC)
├─ release-keystore.jks                      Keystore rilis (rahasia)
└─ keystore.properties                       Konfigurasi signing (rahasia)
```

## Troubleshooting

- **HTTP 403 saat Fetch info/unduh**: server sedang membatasi permintaan atau tautan sudah kedaluwarsa. Tunggu beberapa detik, tekan **Fetch info** lagi, lalu ulangi.
- **"The stream link may have expired"**: ambil ulang info video, lalu mulai unduhan lagi.
- **Video serial tidak bisa diputar di pemutar bawaan**: HEVC/H.265 membutuhkan decoder perangkat. Coba VLC/MPV, atau pilih kualitas 720p/540p. Jika tetap gagal, periksa log aktivitas.
- **Hasil jatuh ke file fMP4 terfragmentasi atau `.ts`**: lihat log aktivitas. File tetap dapat diputar di VLC/MPV; remux bawaan mendukung H.264/HEVC + AAC/HE-AAC.
- **Peringatan Play Protect saat memasang APK**: APK ditandatangani sendiri (bukan dari Play Store). Selama berkas berasal dari build ini, peringatan tersebut adalah positif palsu. Jangan pilih "Uninstal".
- **Penyimpanan penuh saat remux**: gunakan kualitas 720p/540p atau kosongkan ruang terlebih dahulu.
