# Remote STB

<img src="docs/screenshot.jpg" width="300" alt="Tampilan Remote STB">

Aplikasi remote Android TV / Google TV mandiri (tanpa harus membuka aplikasi
Google TV), dengan tampilan seperti remote di aplikasi Google TV: D-pad besar,
tombol OK di tengah, back/home/mic, mute/volume, power, keyboard, dan voice.

Protokol: Android TV Remote v2 (pairing TLS port 6467, remote TLS port 6466),
diimplementasikan ulang dengan Java polos tanpa library tambahan.
Referensi protokol: tronikos/androidtvremote2 (Apache-2.0).

## Fitur

- Cari STB otomatis di Wi-Fi yang sama (mDNS `_androidtvremote2._tcp`),
  plus input IP manual.
- Pairing dengan kode 6 karakter yang muncul di layar STB.
  Identitas (sertifikat klien) disimpan permanen, jadi koneksi berikutnya
  otomatis tanpa pairing ulang.
- D-pad + OK, back, home, mute, volume +/-, power.
  Tekan lama = long-press (mis. volume/D-pad berulang).
- Keyboard: kirim teks ke STB, Enter, backspace.
- **Layar STB** (tombol 🖥 Layar): mirror layar STB langsung di HP memakai
  **scrcpy-server asli** (versi 5.2, dibundel di APK dan di-push ke STB
  lewat ADB; H.264 1280×720, 4 Mbps, sampai 60 fps, tanpa restart berkala).
  Sentuhan dikirim real-time (down/move/up) lewat socket kontrol scrcpy,
  begitu juga tombol D-pad/OK, Back/Home/Play-Pause, dan teks keyboard.
  Perlu ADB STB menyala dan diizinkan sekali di TV.
- Voice: tahan tombol mic, bicara, lepas. Suara HP (PCM 16-bit mono 8 kHz)
  dikirim ke pencarian suara STB. Izin mikrofon diminta saat pertama dipakai.

## Cara pakai pertama kali

1. Install `Remote-STB.apk` di HP (izinkan install dari sumber ini bila diminta).
2. Pastikan HP dan STB satu Wi-Fi, STB menyala.
3. Buka aplikasi **Remote STB**, ketuk pil nama STB di atas.
4. Pilih STB dari daftar, atau pakai IP manual lalu ketuk **Pairing IP ini**.
5. Masukkan kode 6 karakter yang muncul di layar STB/TV, ketuk **Pairing**.
6. Setelah terhubung, coba D-pad, volume, keyboard, lalu tahan mic untuk voice.

Kalau pairing gagal terus: di STB buka Pengaturan > Aplikasi > Lihat semua
aplikasi > tampilkan aplikasi sistem > **Android TV Remote Service** >
Penyimpanan > Hapus data, lalu pairing ulang.

## Build ulang

Butuh JDK 17 dan Android SDK (platform android-34, build-tools 34.0.0).
Di mesin Senja keduanya ada di `~/workspace/tools/`.

```sh
cd ~/workspace/stb-remote
./build.sh
```

Hasil: `Remote-STB.apk` (ditandatangani dengan `remotestb.keystore` di folder
ini, password `remotestb` — jangan hilang, supaya update berikutnya bisa
dipasang menimpa tanpa pairing ulang).

Uji logika protokol (framing protobuf, pairing secret, sertifikat):

```sh
export JAVA_HOME=~/workspace/tools/jdk-17.0.21.1+2
export PATH=$JAVA_HOME/bin:$PATH
mkdir -p build/test
javac -encoding UTF-8 -d build/test \
  src/id/senja/remotestb/Proto.java src/id/senja/remotestb/CertGen.java \
  src/id/senja/remotestb/PairingSecret.java \
  src/id/senja/remotestb/ScrcpyProtocol.java test/id/senja/remotestb/TestMain.java
java -cp build/test id.senja.remotestb.TestMain
```

## Struktur

- `src/id/senja/remotestb/MainActivity.java` — UI + discovery + voice recording
- `src/id/senja/remotestb/TvClient.java` — pairing & sesi remote (termasuk voice)
- `src/id/senja/remotestb/Proto.java` — protobuf wire format minimal
- `src/id/senja/remotestb/CertGen.java` — sertifikat self-signed (DER manual)
- `src/id/senja/remotestb/Identity.java` — identitas klien persisten
- `src/id/senja/remotestb/PairingSecret.java` — hash rahasia pairing
- `src/id/senja/remotestb/RemoteViews.java` — D-pad & tombol ikon
- `src/id/senja/remotestb/MirrorActivity.java` — UI mirror layar STB + decoder H.264
- `src/id/senja/remotestb/ScrcpySession.java` — sesi scrcpy-server (push, launch, stream video/kontrol)
- `src/id/senja/remotestb/ScrcpyProtocol.java` — format protokol scrcpy 5.2 (parser video, pesan kontrol)
- `src/id/senja/remotestb/AdbClient.java` — klien ADB minimal (shell, exec, sync push, stream)
- `assets/scrcpy-server-v5.2` — binary scrcpy-server resmi yang dibundel

## Atribusi

Mirror layar memakai **scrcpy-server 5.2** dari
[Genymobile/scrcpy](https://github.com/Genymobile/scrcpy/releases/tag/v5.2),
© Romain Vimont dan kontributor scrcpy, berlisensi
[Apache License 2.0](LICENSE-scrcpy.txt). Binary `assets/scrcpy-server-v5.2`
adalah aset rilis resmi tanpa modifikasi
(SHA-256 `24c077cb675b72adfa759e9d46a561585201a999fba172e196de85c71aae7e56`,
sesuai `SHA256SUMS.txt` bertanda tangan GPG pada rilis tersebut).
Protokol scrcpy bersifat internal dan berubah antarversi, jadi client di
aplikasi ini hanya kompatibel dengan server versi yang sama persis (5.2).
- Package: `id.senja.remotestb`, min SDK 26, target SDK 34.
