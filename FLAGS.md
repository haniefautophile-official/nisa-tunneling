# FLAGS.md: watchdog multi-resolver (Tahap 1)

Dasar: `net2share/vaydns` commit `a0ff70110d5e96686ab8f4c8e1c44cd09be07a75` (lisensi CC0).

## STATUS GERBANG: BELUM DIUJI
Gerbang kuantitatif (handshake turun >= 40% vs baseline, loss < 2%) **belum diukur**.
Yang sudah ada hanya unit test, cross-compile, dan uji end-to-end di sandbox lewat loopback.

## Flag client baru
| Flag | Default | Rentang (dijepit + log) | Efek |
|---|---|---|---|
| `-udp-resolver-fail-threshold` | 3 | 1-20 | Gagal berturut-turut sebelum resolver dilewati |
| `-udp-resolver-cooldown` | 10s | 1s-5m | Lama dilewati sebelum satu query probe |

Aktif hanya kalau `-udp` berisi lebih dari 1 alamat. Maksimal 8 alamat (sisanya diabaikan + warning).
App tidak mengirim flag ini, jadi APK memakai default.

## Perilaku
- Closed: round-robin. Open: dilewati. Half-open: tepat 1 probe.
- OPENED hanya kalau gagal >= ambang DAN tidak ada satu pun balasan sukses selama 5s (resolver yang sekadar dibatasi tetap dipakai).
- Probe gagal: cooldown diulang. Query sukses apa pun: RECOVERED.
- Kegagalan query lama yang baru selesai tidak memperpanjang cooldown.
- Semua open: fail-open ke yang paling dekat pulih, log ERROR maksimal sekali per cooldown.
- "Gagal" = kirim gagal, atau tidak ada balasan NOERROR sampai `-udp-timeout`.

## Batasan
- `-udp-shared-socket` (shared=1) tidak memakai multi-resolver maupun watchdog.
- Dengan `-udp-accept-errors`, balasan error juga dihitung gagal tetapi tetap diteruskan.
- Resolver yang menjawab NOERROR tetapi tidak berguna dianggap sehat.
- Tiap probe ke resolver mati mengorbankan 1 paket (dikirim ulang oleh KCP).
- Versi awal (tanpa syarat 5s) bolak-balik OPENED di DNS operator saat diuji di HP.
- Backoff per worker (bawaan VayDNS, sampai 5s) tidak diubah.

## Perubahan dependensi: kcp-go
Fork `net2share/kcp-go` @ `416ba9d3856d` dibuang, diganti `xtaci/kcp-go` **v5.6.72** (bukan v5.6.61).
- Simbol yang dipakai (NewConn2, ServeConn, UDPSession, Listener, Set*/Get*) semuanya ada di upstream.
- Tetapi v5.6.61 menolak MTU < 50, sedangkan VayDNS mengizinkan 25. Diuji: SetMtu(25/40) = false di 5.6.61, true di 5.6.72.
- Commit VayDNS `3cbb488` memakai fork hanya untuk batas MTU itu; v5.6.72 adalah tag upstream pertama yang memuatnya.
- Header KCP tetap 24 byte. Isi commit fork sendiri tidak bisa dibandingkan karena sudah hilang,
  jadi **uji client baru terhadap server produksi lama sebelum rilis**.
- `go mod tidy` tanpa diff dan `go mod verify` bersih.

## Yang sudah diverifikasi
- Semua step `run` di `build-dnstt-client.yml` dijalankan berurutan dan lolos.
- `go build`, `go vet`, `go test ./...`, `go test -race -count=5` (watchdog) lolos. 7 unit test watchdog.
- CI: client arm64-v8a + armeabi-v7a, server amd64 + arm64, CGO_ENABLED=0.
- Jalur APK (`nisa/build-vaydns.py`): hanya arm64-v8a.
- End-to-end dengan resolver diam nyata, pulih, semua mati, pulih lagi (log di `e2e-watchdog.log`).

## Belum diverifikasi
- Run di GitHub Actions asli (build di sini memakai mirror modul lokal karena proxy.golang.org tidak terjangkau).
- armeabi-v7a jalur APK (butuh NDK) dan build APK penuh.
- HP fisik, jaringan operator, kompatibilitas dengan server lama.
