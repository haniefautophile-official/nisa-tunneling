# 2.4.55

- Pesan kegagalan SSH lebih jelas: bila server menutup koneksi setelah tahap login dimulai (biasanya akun SSH
  kedaluwarsa, terkunci, atau ditolak server), tab Log kini menambahkan petunjuk untuk memeriksa akun. Pesan asli
  tetap tampil. Server tanpa banner login tidak memicu petunjuk ini.
- Profil, format .nisa, dan pengaturan lama tidak berubah.

# 2.4.54

- Perbaikan koneksi putus saat trafik padat (mis. speedtest) lewat SlowDNS: pengaman "sedang ada transfer" yang
  seharusnya menahan restart SlowDNS dan mode pesawat ternyata tidak pernah menerima data kecepatan, jadi ping gagal
  sesaat saat jalur penuh bisa memicu restart yang memutus semua koneksi. Sekarang kecepatan trafik diukur terus
  selama koneksi hidup (termasuk layar mati) dan restart ditunda selama ada transfer.
- Pengaturan notifikasi kecepatan tidak berubah: teks kecepatan tetap hanya muncul bila diaktifkan.
- Profil, format .nisa, dan pengaturan lama tidak berubah.

# 2.4.53

- Tampilan baru Cyber Red 3D Neon: tema merah-hitam menggantikan biru. Tab MAIN dan LOG berbentuk heksagon 3D dengan
  border dan glow merah neon, tab aktif menyala merah, tab nonaktif hitam beraksen silver.
- Header kini "NISA" chrome silver dan "VPN" merah neon. Wallpaper hitam polos dengan perisai N merah di tengah.
- Panel Log berbingkai merah neon (teks ping tetap hijau), dengan titik merah dan ikon tempat sampah di "HAPUS LOG".
- Bottom bar: ikon sinyal merah dan cincin neon di tombol konek. Ikon aplikasi diganti perisai N merah.
- Hanya perubahan tampilan: koneksi, SSH, SlowDNS, ping, profil, format .nisa, dan pengaturan lama tidak berubah.

# 2.4.52

- Profil VLESS, VMess, dan Trojan kini punya blok "Metode" dengan tiga pilihan yang bisa digabung: Payload, TLS, dan
  SlowDNS (seperti di aplikasi pembanding). Payload kustom, SNI, versi TLS, dan izin koneksi tidak aman diisi di form
  yang sama.
- Payload dan TLS berjalan lewat penerus lokal di depan Xray, jadi bisa dipakai bersama SlowDNS. Dengan transport
  HTTPUpgrade, payload yang mengirim upgrade-nya (balasan 101 dibaca aplikasi) dan Xray otomatis memakai TCP mentah,
  supaya handshake tidak terkirim dua kali. Saat metode TLS aktif, bagian Keamanan Xray disembunyikan.
- Proxy jarak jauh dipakai bila SlowDNS mati; saat SlowDNS aktif, sambungan keluar lewat server DNS.
- Profil lama, link, dan format .nisa tidak berubah. Kolom baru ikut terbawa saat profil dibagikan.

# 2.4.51

- SlowDNS lebih cepat pulih saat macet: ping yang tidak dibalas dianggap gagal setelah 8 detik (sebelumnya bisa
  menunggu sampai 80 detik), dan dnstt dimulai ulang setelah 2 kali gagal berturut-turut.
- Setelah dnstt dimulai ulang, aplikasi memberi waktu 30 detik untuk tersambung sebelum lanjut ke Auto on/off
  mode pesawat, jadi tidak bolak-balik mode pesawat saat sinyal sedang jelek.
- Interval Auto ping kini boleh desimal (mis. 0.5 atau 0,5 detik). Kosong tetap 0,1 detik.
- Server SlowDNS diperbaiki: query tidak lagi nyasar antar server, YouTube dan pindah aplikasi lebih lancar.
- Profil, format .nisa, dan pengaturan lama tidak berubah.

# 2.4.50

- Auto on/off mode pesawat kini benar-benar memulihkan akun SSH: setelah mode pesawat, koneksi SSH ikut
  disambung ulang, tidak hanya core.
- SSH tidak lagi berhenti permanen saat server sedang mati atau reboot: aplikasi terus mencoba dengan jeda
  bertahap dan tersambung sendiri begitu server hidup lagi.
- Kalau 5 percobaan mode pesawat belum berhasil, aplikasi menunggu 3 menit lalu mencoba lagi, tidak terkunci
  sampai VPN dimatikan manual.
- Auto ping kembali agresif: bawaan 0,1 detik di semua protokol (termasuk SlowDNS). Kalau kolom interval diisi,
  angka itu yang dipakai apa adanya.
- Baris ping di tab Log kini tampil tiap 1 detik (sebelumnya tiap 30 detik), ping gagal tetap selalu tampil.
- Profil, format .nisa, dan pengaturan lama tidak berubah.

# 2.4.49

- Koneksi lebih ringan: Auto ping kini tiap 5 detik saat koneksi sehat (10 detik di SlowDNS), lalu otomatis
  kembali ke 1 detik begitu ada ping gagal, jadi deteksi macet dan Auto on/off mode pesawat tetap cepat.
  Interval yang sudah kamu atur sendiri tidak berubah.
- Fake DNS kini juga bekerja untuk akun SSH: halaman baru lebih cepat terbuka lewat SlowDNS.
  Aktifkan di Pengaturan > Fake DNS, lalu sambung ulang.
- Tab Log dan layar Trafik lebih ringan dan lebih hemat baterai.
- Profil, format .nisa, dan pengaturan lama tidak berubah.
