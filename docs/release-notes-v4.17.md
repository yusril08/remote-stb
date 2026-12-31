Remote Android TV / Google TV mandiri: D-pad, OK, back/home, volume, power, keyboard, voice, dan mirror layar STB dengan kontrol sentuh.

## Yang baru

### v4.17
- **Pairing dua HP tidak saling menendang lagi.** Sebelumnya semua HP memakai identitas sertifikat yang sama, jadi pairing HP kedua menimpa pairing HP pertama dan harus pairing ulang setiap berganti HP. Sekarang tiap HP punya identitas unik sendiri (merek + model + kode acak yang tersimpan permanen), jadi dua HP atau lebih bisa terdaftar bersamaan di satu STB.
- Catatan: setelah update ke v4.17, pairing perlu diulang **sekali** di tiap HP. Setelah itu langsung tersambung tanpa pairing lagi. Izin ADB untuk mirror tetap berlaku, tidak perlu izin ulang.

### v4.16
- **Mirror layar jauh lebih mulus.** Backend mirror diganti dari `screenrecord` ke scrcpy-server 5.2 asli yang tertanam di APK: video H.264 720p, 4 Mbps, hingga 60 fps, tanpa restart berkala.
- Sentuhan, tombol, dan teks di mode mirror dikirim lewat socket kontrol scrcpy secara real-time, jadi geser dan ketuk terasa langsung.

## Install

Unduh APK di bawah, pasang, pastikan HP dan STB satu Wi-Fi, lalu pairing dengan kode 6 karakter di layar STB.
