# 2.4.59

- Auto ping lebih ringan: bawaan kini 2 detik (sebelumnya 0,1 detik, 10 permintaan tiap detik). Saat ada ping gagal atau lambat (di atas 1,5 detik), ping otomatis dipercepat sementara sampai koneksi stabil lagi, lalu kembali ke 2 detik.
- Ping lambat kini selalu tercatat di tab LOG, jadi lonjakan ping kelihatan.
- Yang ingin tetap rapat seperti sebelumnya bisa mengisi kolom interval auto ping dengan 0.1.
- SlowDNS mode Otomatis: kalau DNS operator, 8.8.8.8, dan 1.1.1.1 tidak ada yang membalas di suatu lokasi, aplikasi otomatis menguji daftar resolver cadangan (DNS operator dan DNS publik) lalu memakai yang sehat. Berlaku untuk semua profil SlowDNS (SSH, v2ray, trojan).
- Bagikan file .nisa kini bisa disertai catatan, baik untuk file standar maupun terkunci: mendukung HTML (tebal, miring, garis bawah, judul, warna, tautan) dengan tombol format dan pratinjau. Catatan tidak ikut pada bagikan link atau QR.
- Catatan dari file .nisa tampil tetap di halaman depan (seperti Note di HTTP Custom) selama akun itu dipilih. Ketuk kartunya untuk membuka atau menutup.
- Animasi loading bernuansa hacker dengan logo Hanief Autophile saat aplikasi dibuka. Ketuk layar untuk melewati.
