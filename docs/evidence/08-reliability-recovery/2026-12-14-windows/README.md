# Validasi restore PostgreSQL — Windows, 14 Desember 2026

Backup database `gearrent_latest` berhasil dipulihkan ke database baru
`gearrent_validation_20261214_212809` pada server PostgreSQL yang sama.
Jumlah baris dan hash isi enam tabel cocok dengan sumber.

| Metadata | Nilai |
| --- | --- |
| Waktu | 14 Desember 2026, 21:28:09–21:28:23 WIB (UTC tersedia di JSON) |
| Pelaksanaan | Agent pada laptop Muhammad Kevin Rasendriya, atas permintaan pengguna |
| Lingkungan | Windows, Docker, container `gearrent-latest-postgres` |
| Commit checkout saat uji | `a1f9f61ac9c0fd1b5b416c3af9f418927fa037a4` |
| Cakupan versi | Commit checkout alat kerja, bukan bukti versi image aplikasi yang sedang berjalan |
| Bukti | [verification.json](verification.json), disalin utuh dari hasil eksekusi lokal |

## Metode dan hasil

1. Membaca semua tabel `public` dari database sumber, menghitung baris dan hash isi.
2. Menjalankan `pg_dump -U capstone -d gearrent_latest -Fc` melalui `docker exec`;
   stdout biner disimpan langsung ke file. Arsip diperiksa dengan `pg_restore --list`.
3. Membaca ulang sumber setelah backup untuk memeriksa perubahan selama pencadangan.
4. Membuat database validasi baru dengan nama unik tanpa menghapus database yang ada.
5. Menjalankan `pg_restore -U capstone -d gearrent_validation_20261214_212809
   --no-owner --exit-on-error --single-transaction` dengan arsip sebagai stdin.
6. Membandingkan jumlah baris dan hash sumber sebelum/sesudah backup dengan hasil restore.

Hash tabel dihitung dengan SHA-256 atas keluaran baris `to_jsonb(t)::text` yang
diurutkan menggunakan collation `C`, dipisahkan newline dan diproses dengan
`strip()` sebelum encoding UTF-8. Perbandingan mencakup isi baris tabel; bukan
verifikasi tersendiri terhadap nilai sequence, seluruh objek skema atau akses API.

| Tabel | Sumber sebelum/sesudah | Restore | Hash cocok |
| --- | ---: | ---: | --- |
| tenants | 2 | 2 | Ya |
| equipment_units | 6 | 6 | Ya |
| reservations | 3 | 3 | Ya |
| reservation_items | 3 | 3 | Ya |
| inspection_records | 4 | 4 | Ya |
| maintenance_records | 1 | 1 | Ya |

Arsip berukuran **14.986 byte**. Durasi perintah backup **0,771 detik** dan restore
**0,434 detik**, termasuk overhead pemanggilan Docker dari host. SHA-256 arsip:
`2b8764eb6bf572cb351db17306043ef3404d3938bbcb9ef57b3c4e983e8734e8`.
File `.dump` dan daftar objek arsip disimpan lokal; dump tidak dipublikasikan di Git.
JSON hanya memuat metadata, jumlah baris dan hash, tanpa isi baris atau kredensial.

## Batas kesimpulan

Hasil mendukung penggunaan backup ini untuk pemulihan database pada lingkungan
lokal yang diuji. Database aplikasi tidak ditimpa; aplikasi tidak dialihkan ke
database hasil restore. Tidak ada workload konkuren yang sengaja dijalankan.
Pemeriksaan sumber sebelum/sesudah tidak membuktikan tidak adanya semua kemungkinan
perubahan sementara di antaranya.

**RPO database: belum terverifikasi.** Backup manual belum membuktikan jadwal
harian, salinan off-site atau batas kehilangan data maksimal 24 jam. Durasi restore
di atas juga bukan RTO layanan end-to-end. File foto/MinIO, kegagalan seluruh host,
dan pengujian Linux tidak tercakup dalam eksekusi ini. Hasil ini terpisah dari
pengujian Linux yang disebut dalam laporan akhir.
