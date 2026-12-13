# RTTS (Android)

Real Time Translate Screen (RTTS)

Aplikasi terjemahan teks di layar HP. Bulatan mengambang di pinggir layar, tap untuk menyalakan atau mematikan terjemahan. Teks di layar dikenali di HP (ML Kit), lalu diterjemahkan langsung di HP lewat ML Kit. Model bahasanya diunduh sekali, setelah itu bisa dipakai tanpa internet.

Dukung pengembang: https://saweria.co/RizkyAhmad9

## Satu aplikasi, Fitur AI bisa dinyalakan sendiri

RTTS hanya satu aplikasi (satu APK, `RTTS.apk`).

- **Fitur AI mati (bawaan).** RTTS berjalan sepenuhnya di HP. Tidak ada permintaan ke Gemini, tidak ada kunci atau data AI di HP, dan semua tombol AI (Tanya AI) disembunyikan.
- **Fitur AI menyala.** Nyalakan saklar **Fitur AI (Gemini)** di halaman Pengaturan, lalu isi kunci API Gemini. Terjemahan memakai Google Gemini lewat internet (kalau Gemini gagal, otomatis kembali ke ML Kit), dan tombol **Tanya AI** muncul di Lensa, halaman Teks, Percakapan, menu "Pilih teks", dan menu bulatan layar.
- **Mematikan lagi.** Matikan saklarnya, lalu setujui penghapusan. Kunci, tanda aktif, dan semua data AI dihapus dari HP, dan tombol AI hilang lagi.

Gemini berjalan di server Google, jadi tidak ada model AI besar yang diunduh ke HP. Data AI di HP hanya kunci dan tanda aktif, dan keduanya dihapus saat fitur dimatikan. Kunci gratis dibuat di aistudio.google.com/apikey. Di kunci gratis, Google boleh memakai isi permintaan untuk mengembangkan produknya, jadi jangan dipakai untuk data pribadi atau rahasia.

Catatan: izin internet tetap ada di aplikasi, karena dipakai untuk mengunduh model bahasa ML Kit dan untuk mengecek pembaruan. Saat Fitur AI mati, tidak ada teks dari layar yang dikirim ke mana pun.

## Build APK lewat GitHub

1. Buat repository baru di GitHub (sebaiknya private).
2. Upload semua file di folder ini, termasuk folder `.github/workflows/`.
3. Setiap push menjalankan workflow **Build APK**. Hasilnya muncul di halaman Releases sebagai `build-N` dengan berkas `RTTS.apk`.
4. Install APK-nya di HP. Jika diminta, izinkan instalasi dari sumber tidak dikenal.

Kalau secret `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, dan `KEY_PASSWORD` diisi, APK ditandatangani dengan kunci tetap sehingga build baru bisa menimpa (update) yang lama. Tanpa itu, dipakai kunci debug bawaan.

Catatan: upload lewat browser HP membuat struktur folder hilang. Cara yang lebih rapi adalah lewat Termux (`unzip`, lalu `git push`).

## Cara pakai

1. Buka aplikasi, lalu pilih bahasa asal dan tujuan di Pengaturan.
2. Tekan **1** untuk memberi izin "tampil di atas aplikasi lain".
3. Tekan **2**, lalu setujui izin rekam layar.
4. Bulatan muncul di pinggir layar. Tap untuk menyalakan terjemahan, tap lagi untuk mematikan.
5. Geser bulatan kalau menutupi teks. Untuk berhenti, tekan **Hentikan** di notifikasi.

## Batasan saat ini

- Bahasa Arab, Thai, dan Cyrillic belum didukung, karena ML Kit belum mendukung huruf-huruf itu.
- Hasil terjemahan berkedip sebentar setiap siklus, karena layar perlu disembunyikan sejenak saat diambil.
- Rotasi layar belum ditangani. Kalau layar diputar, perekaman perlu dimulai ulang.
- Vivo (Funtouch OS) kadang mematikan layanan latar. Matikan pembatasan baterai untuk aplikasi ini dan aktifkan autostart.
- Di aplikasi yang memblokir perekaman layar (misalnya banking), teks tidak akan terbaca.
- Tanpa Fitur AI, terjemahan berjalan di HP lewat ML Kit. Tidak perlu API key atau akun. Teks di layar tidak dikirim ke server mana pun. Hanya model bahasa yang diunduh dari server Google, sekali saat pertama kali dipakai.
