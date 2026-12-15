# rmdroid

Kontrol dan akses HP Android untuk agen AI melalui **MCP (Streamable HTTP)** + **WebSocket Relay** + **Aplikasi Android (Kotlin)** dengan **persetujuan eksplisit per aksi** di layar HP dan **tombol matikan darurat (kill switch)**.

---

## Arsitektur

```
[AI Agent]
   │  Streamable HTTP POST/GET/DELETE /mcp
   │  Authorization: Bearer <MCP_TOKEN>
   ▼
[rmdroid-mcp] (127.0.0.1:8788)
   │  Internal HTTP /api/command
   │  Authorization: Bearer <RELAY_INTERNAL_TOKEN>
   ▼
[rmdroid-relay] (127.0.0.1:8787) ──► relay/logs/audit.jsonl (mode 600)
   ▲
   │  Outbound WebSocket /ws/phone (HP dial keluar -> aman di belakang NAT)
   │  Authorization: Bearer <PHONE_TOKEN> + X-Device-Id: <DEVICE_ID>
   │  (Single registered device lock)
[rmdroid Android App] (Kotlin, minSdk 26)
   ├── Foreground Service + OkHttp WebSocket auto-reconnect
   ├── ApprovalManager + ApprovalActivity (popup Izinkan/Tolak, timeout = Tolak)
   ├── Emergency Kill Switch (di UI utama + tombol notifikasi persistent)
   ├── AccessibilityService (UI tree, tap, swipe, ketik)
   ├── NotificationListenerService (baca notifikasi)
   ├── MediaProjection (screenshot)
   └── LocationManager & Storage (/sdcard sandboxed)
```

### Model Keamanan
1. **Izin per aksi (Defense-in-Depth)**: Baik relay maupun aplikasi Android sama-sama memberlakukan kebijakan izin. Di Android, daftar non-sensitif di-hardcode hanya `phone_status` — aplikasi tidak pernah mempercayai relay untuk melewati popup pada perintah sensitif.
2. **Timeout = Tolak**: Jika Asca tidak menekan **Izinkan** sebelum waktu habis (default 30 detik), popup otomatis ditutup dan perintah ditolak.
3. **Satu HP terdaftar**: Relay hanya mengizinkan satu `X-Device-Id` (bisa dipin lewat `ALLOWED_DEVICE_ID` di `.env`, atau otomatis mengunci ke HP pertama yang berhasil autentikasi di `relay/data/registered-device.json` mode `600`). HP kedua ditolak `403 Forbidden`.
4. **Semua endpoint wajib Bearer token**: Tidak ada port/route tanpa autentikasi. Perbandingan token menggunakan `crypto.timingSafeEqual`. Default bind ke `127.0.0.1`.
5. **Audit log & log aksi lokal**: Semua koneksi, kegagalan auth, perintah, keputusan izin, dan kill switch dicatat di `relay/logs/audit.jsonl` (payload base64 screenshot otomatis diringkas) dan juga tampil di UI aplikasi Android.
6. **Tombol Matikan Darurat**: Sekali tap langsung menolak semua approval aktif, memutus WebSocket, menghentikan foreground service, dan memblokir reconnect sampai dinonaktifkan manual.

---

## Struktur Proyek

```
rmdroid/
├── .github/workflows/build-apk.yml   # GitHub Actions build debug APK & upload artifact
├── .env.example                      # Template konfigurasi (jangan commit .env!)
├── package.json                      # Script root (gen-env, start:relay, start:mcp, test)
├── scripts/generate-env.mjs          # Generator .env mode 600 dengan token acak 256-bit
├── relay/
│   ├── package.json
│   └── src/
│       ├── index.js                  # Entrypoint server relay
│       ├── server.js                 # WebSocket + HTTP API terautentikasi
│       ├── config.js                 # Validasi .env & daftar aksi
│       ├── security.js               # Timing-safe auth, single-device lock, audit redactor
│       ├── audit.js                  # Append-only JSONL audit logger
│       └── mock-phone.js             # Simulasi HP Android untuk uji lokal
├── mcp/
│   ├── package.json
│   └── src/
│       ├── index.js                  # Entrypoint MCP server
│       ├── server.js                 # Streamable HTTP transport (/mcp) + Bearer auth
│       ├── tools.js                  # Registrasi 10 tool MCP
│       ├── relay-client.js           # Client HTTP ke relay
│       └── config.js                 # Konfigurasi & validasi token
├── android/                          # Proyek Android Gradle (Kotlin, minSdk 26, targetSdk 35)
│   ├── build.gradle.kts
│   ├── settings.gradle.kts
│   ├── gradle/wrapper/gradle-wrapper.properties
│   └── app/src/main/
│       ├── AndroidManifest.xml
│       ├── res/                      # Layout, tema, icon adaptif, config Accessibility
│       └── java/id/rmdroid/app/      # Services, ApprovalManager, CommandExecutor, UI
└── tests/
    └── e2e.test.mjs                  # Uji E2E: auth, single-device, 10 tool, approval/deny/timeout, kill switch
```

---

## Daftar MCP Tool

| Tool | Deskripsi | Butuh Popup Izin? |
|---|---|---|
| `phone_status` | Baterai, charging, suhu, jaringan, status layar/kunci, kesiapan izin Android | **Tidak** |
| `phone_notifications` | Baca notifikasi aktif & riwayat notifikasi terbaru (bisa filter `packageName`) | **Ya** |
| `phone_files` | `list`, `stat`, atau `read` file teks di bawah `/sdcard` (anti path-traversal) | **Ya** |
| `phone_location` | Lokasi GPS/jaringan (lat, lng, akurasi, provider) | **Ya** |
| `phone_screenshot` | Screenshot layar via MediaProjection (mengembalikan MCP image block) | **Ya** |
| `phone_ui_tree` | Pohon node UI aktif via AccessibilityService | **Ya** |
| `phone_tap` | Tap / long-press di koordinat `(x, y)` | **Ya** |
| `phone_swipe` | Swipe dari `(x1, y1)` ke `(x2, y2)` | **Ya** |
| `phone_type` | Ketik teks ke input yang sedang fokus | **Ya** |
| `phone_open_app` | Buka aplikasi berdasarkan `packageName` atau `appName` | **Ya** |

---

## Cara Build APK (GitHub Actions)

Build APK dijalankan di GitHub Actions agar tidak membebani VPS:

1. Push repo ini ke `https://github.com/io-ninja/rmdroid.git` (lihat bagian **Push ke GitHub** di bawah).
2. Buka tab **Actions** di repositori GitHub -> workflow **Build Debug APK** otomatis berjalan pada push (atau klik **Run workflow** secara manual).
3. Setelah selesai, unduh artifact **`rmdroid-debug-apk`** yang berisi `app-debug.apk`.

---

## Cara Pasang & Setup di HP Android

1. Pindahkan `app-debug.apk` ke HP dan install (izinkan *Install unknown apps*).
2. Buka aplikasi **rmdroid**:
   - Salin **Device ID** yang tampil di layar aplikasi (opsional: tempel ke `ALLOWED_DEVICE_ID` di `.env` VPS).
   - Isi **Relay WebSocket URL** (contoh: `wss://<domain-relay-anda>/ws/phone`).
   - Isi **`PHONE_TOKEN`** (ambil dari `.env` di VPS).
3. Aktifkan izin sistem lewat tombol di kartu **Izin Sistem Android**:
   - **Accessibility** -> aktifkan *rmdroid Screen Control* (untuk UI tree, tap, swipe, ketik).
   - **Notifikasi** -> aktifkan *rmdroid Notification Reader*.
   - **Screenshot** -> tap untuk memberi izin *MediaProjection* (catatan: Android me-reset izin ini setiap restart HP/service).
   - **Lokasi/Notif** -> izinkan Lokasi & Notifikasi Popup.
   - **Akses File** -> izinkan *All files access* jika ingin memakai `phone_files`.
   - **Popup Overlay** -> direkomendasikan agar popup persetujuan langsung muncul di atas aplikasi lain.
4. Tap **Hubungkan**. Status berubah menjadi **Terhubung ke Relay** dan notifikasi foreground muncul dengan tombol cepat **MATIKAN DARURAT**.

---

## Cara Menjalankan Relay & MCP di VPS (Lokal)

```bash
cd ~/apps/rmdroid

# 1. Install dependensi
(cd relay && npm install)
(cd mcp && npm install)

# 2. Buat .env (mode 600, token acak kuat)
npm run gen-env
ls -la .env   # pastikan -rw------- (600)

# 3. Jalankan Relay (terminal 1, bind 127.0.0.1:8787)
npm run start:relay

# 4. Jalankan MCP Server (terminal 2, bind 127.0.0.1:8788)
npm run start:mcp
```

### Konfigurasi MCP Client (Contoh)
Arahkan client MCP Streamable HTTP ke:
- URL: `http://127.0.0.1:8788/mcp`
- Header: `Authorization: Bearer <MCP_TOKEN dari .env>`

> **Catatan Deployment**: Saat ini keduanya hanya bind ke `127.0.0.1` (belum dipublikasikan). Nanti saat siap menghubungkan HP fisik lewat internet, pasang reverse proxy TLS (mis. Caddy/Nginx/Cloudflare Tunnel) yang hanya meneruskan path `/ws/phone` ke `127.0.0.1:8787` dengan WSS/HTTPS — jangan pernah expose `/api/*` atau `/mcp` ke publik tanpa TLS dan token.

---

## Uji Lokal dengan Mock Phone

```bash
# Jalankan seluruh test suite E2E (auth, single-device, 10 tool, approve/deny/timeout, kill switch, audit log)
npm test

# Atau jalankan mock phone interaktif terpisah melawan relay lokal:
npm run mock-phone -- approve   # opsi: approve | deny | timeout
```

---

## Push ke GitHub (`io-ninja/rmdroid`)

Repo lokal sudah diinisialisasi dengan remote `origin` mengarah ke `https://github.com/io-ninja/rmdroid.git`. Karena VPS ini belum memiliki kredensial GitHub untuk repo privat tersebut, jalankan dari mesin/shell yang sudah login GitHub (atau gunakan PAT / SSH key):

```bash
cd ~/apps/rmdroid
git status        # pastikan .env TIDAK ikut ter-track
git push -u origin main
```

Atau dengan SSH jika SSH key GitHub tersedia:
```bash
git remote set-url origin git@github.com:io-ninja/rmdroid.git
git push -u origin main
```
