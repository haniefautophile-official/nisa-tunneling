// sshsocks: klien SSH kecil yang membuka SOCKS5 lokal (setara "ssh -D").
// Lapisan sambungan (opsional, bisa digabung):
//   -connect  : alamat TCP yang benar-benar dituju (mis. 127.0.0.1:10899 untuk SlowDNS)
//   -proxy    : HTTP proxy jarak jauh [user:pass@]host:port
//   -tls/-sni : bungkus dengan TLS memakai SNI tertentu
//   -payload-file : kirim payload HTTP kustom sebelum SSH dimulai
// Password dibaca dari environment SSH_PASS (tidak lewat argumen proses).
package main

import (
	"bufio"
	"crypto/tls"
	"encoding/base64"
	"encoding/binary"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"golang.org/x/crypto/ssh"
)

var fwdErrs int32

// payloadReqs: jumlah request HTTP di payload. Balasan non-2xx boleh dilewati sebanyak (payloadReqs-1),
// karena payload "GET / ... [crlf][crlf]PATCH / ... Upgrade: websocket" dijawab 301 dulu, baru 101.
var payloadReqs int

var reqLineRe = regexp.MustCompile(`(?m)^[A-Z]{3,10} \S+ HTTP/1\.[01]\r?$`)

type bufConn struct {
	net.Conn
	r *bufio.Reader
}

func (c *bufConn) Read(p []byte) (int, error) { return c.r.Read(p) }

var (
	fHost      = flag.String("host", "", "alamat SSH host:port")
	fUser      = flag.String("user", "", "nama pengguna SSH")
	fListen    = flag.String("listen", "127.0.0.1:10898", "alamat SOCKS5 lokal")
	fConnect   = flag.String("connect", "", "timpa alamat TCP tujuan (mis. 127.0.0.1:10899)")
	fProxy     = flag.String("proxy", "", "HTTP proxy [user:pass@]host:port")
	fTLS       = flag.Bool("tls", false, "bungkus sambungan dengan TLS")
	fSNI       = flag.String("sni", "", "SNI untuk TLS")
	fPayload   = flag.String("payload-file", "", "berkas payload HTTP")
	fKnownHost = flag.String("known-hosts", "", "berkas sidik jari host SSH")
	fHandshake = flag.Int("handshake", 30, "batas waktu jabat tangan + login SSH (detik)")
	fKeepAlive = flag.Int("keepalive-timeout", 30, "batas tunggu balasan keepalive SSH (detik)")
	fConns     = flag.Int("conns", 1, "jumlah sambungan SSH paralel (1-4); tambahan bersifat best-effort")
)

func main() {
	log.SetFlags(0)
	log.SetPrefix("[sshsocks] ")
	flag.Parse()
	pass := os.Getenv("SSH_PASS")
	if *fHost == "" || *fUser == "" {
		log.Fatal("butuh -host dan -user")
	}

	client, err := connectSSH(pass, true)
	if err != nil {
		log.Fatal(err)
	}
	log.Printf("SSH tersambung ke %s sebagai %s", *fHost, *fUser)

	pl := &pool{}
	primary := &member{c: client}
	pl.add(primary)
	go keepAlive(client)

	ln, err := net.Listen("tcp", *fListen)
	if err != nil {
		log.Fatalf("gagal listen %s: %v", *fListen, err)
	}
	log.Printf("SOCKS5 siap di %s", *fListen)
	t0 := time.Now()
	go func() {
		err := client.Wait()
		log.Printf("sambungan SSH terputus setelah %s: %v", time.Since(t0).Round(time.Second), err)
		os.Exit(2)
	}()
	if n := *fConns; n > 1 {
		if n > maxConns {
			n = maxConns
		}
		go growPool(pl, pass, n-1)
	}
	for {
		c, err := ln.Accept()
		if err != nil {
			log.Fatalf("accept: %v", err)
		}
		tuneTCP(c)
		go handleSocks(c, pl)
	}
}

// maxConns: batas atas sambungan SSH paralel supaya tidak membebani server dan batas login akun.
const maxConns = 4

// connectSSH: satu sambungan SSH utuh (rantai TCP/proxy/TLS/payload + login). Pesan galat sama
// dengan versi lama karena tampil di tab LOG. Banner server hanya dicetak untuk sambungan utama.
func connectSSH(pass string, primary bool) (*ssh.Client, error) {
	conn, err := dialChain()
	if err != nil {
		return nil, fmt.Errorf("gagal membuat sambungan: %v", err)
	}
	cfg := &ssh.ClientConfig{
		User:            *fUser,
		Auth:            []ssh.AuthMethod{ssh.Password(pass), keyboardInteractive(pass)},
		HostKeyCallback: tofu(*fKnownHost, *fHost),
		Timeout:         time.Duration(*fHandshake) * time.Second,
	}
	if primary {
		cfg.BannerCallback = showBanner
	}
	// NewClientConn tidak memakai cfg.Timeout; tanpa batas ini helper menggantung bila server diam.
	_ = conn.SetDeadline(time.Now().Add(time.Duration(*fHandshake) * time.Second))
	cc, chans, reqs, err := ssh.NewClientConn(conn, *fHost, cfg)
	if err != nil {
		conn.Close()
		return nil, fmt.Errorf("SSH gagal: %v", err)
	}
	_ = conn.SetDeadline(time.Time{})
	return ssh.NewClient(cc, chans, reqs), nil
}

// member: satu sambungan SSH di dalam pool beserta jumlah aliran yang sedang berjalan.
type member struct {
	c      *ssh.Client
	active int32
}

// pool: beberapa sambungan SSH ke server yang sama. Satu sambungan TCP sering dibatasi kecepatannya
// oleh CDN/proxy/server per-alur, jadi aliran dibagi ke beberapa sambungan (yang paling longgar dulu).
type pool struct {
	mu sync.RWMutex
	ms []*member
	rr uint32
}

func (p *pool) add(m *member) {
	p.mu.Lock()
	p.ms = append(p.ms, m)
	p.mu.Unlock()
}

func (p *pool) remove(m *member) {
	p.mu.Lock()
	for i, x := range p.ms {
		if x == m {
			p.ms = append(p.ms[:i:i], p.ms[i+1:]...)
			break
		}
	}
	p.mu.Unlock()
}

// pick: anggota dengan aliran aktif paling sedikit; seri dibagi bergiliran.
func (p *pool) pick() *member {
	p.mu.RLock()
	defer p.mu.RUnlock()
	n := len(p.ms)
	if n == 0 {
		return nil
	}
	start := int(atomic.AddUint32(&p.rr, 1) % uint32(n))
	best := p.ms[start]
	for i := 1; i < n; i++ {
		m := p.ms[(start+i)%n]
		if atomic.LoadInt32(&m.active) < atomic.LoadInt32(&best.active) {
			best = m
		}
	}
	return best
}

// growPool: buka sambungan tambahan di latar belakang. Kegagalan (mis. akun dibatasi 1 login)
// tidak pernah mengganggu sambungan utama: dicoba lagi sebentar lalu menyerah.
func growPool(p *pool, pass string, extra int) {
	for i := 0; i < extra; i++ {
		go func(idx int) {
			time.Sleep(time.Duration(2+idx) * time.Second)
			fails := 0
			for {
				c, err := connectSSH(pass, false)
				if err != nil {
					fails++
					if fails >= 2 {
						log.Printf("pool: sambungan tambahan #%d dilewati (%v)", idx+2, err)
						return
					}
					time.Sleep(10 * time.Second)
					continue
				}
				fails = 0
				m := &member{c: c}
				p.add(m)
				go keepAlive(c)
				log.Printf("pool: sambungan tambahan #%d login", idx+2)
				t := time.Now()
				err = c.Wait()
				p.remove(m)
				log.Printf("pool: sambungan tambahan #%d putus setelah %s: %v", idx+2, time.Since(t).Round(time.Second), err)
				// Putus cepat berulang = server menendang login ganda; jangan paksa terus.
				if time.Since(t) < 30*time.Second {
					return
				}
				time.Sleep(3 * time.Second)
			}
		}(i)
	}
}

// tuneTCP: matikan Nagle dan aktifkan keepalive. Buffer soket sengaja tidak diubah supaya
// auto-tuning kernel tetap bekerja.
func tuneTCP(c net.Conn) {
	if t, ok := c.(*net.TCPConn); ok {
		_ = t.SetNoDelay(true)
		_ = t.SetKeepAlive(true)
		_ = t.SetKeepAlivePeriod(30 * time.Second)
	}
}

var ansiRe = regexp.MustCompile("\x1b\\[[0-9;?]*[ -/]*[@-~]")

// showBanner: banner SSH dari pemilik server (dikirim sebelum login), dicetak per baris.
func showBanner(msg string) error {
	msg = ansiRe.ReplaceAllString(msg, "")
	for _, line := range strings.Split(strings.ReplaceAll(msg, "\r", ""), "\n") {
		if t := strings.TrimSpace(line); t != "" {
			log.Printf("banner: %s", t)
		}
	}
	return nil
}

func keyboardInteractive(pass string) ssh.AuthMethod {
	return ssh.KeyboardInteractive(func(_, _ string, qs []string, _ []bool) ([]string, error) {
		a := make([]string, len(qs))
		for i := range a {
			a[i] = pass
		}
		return a, nil
	})
}

// tofu: simpan sidik jari host saat pertama kali, tolak jika berubah.
func tofu(file, host string) ssh.HostKeyCallback {
	return func(_ string, _ net.Addr, key ssh.PublicKey) error {
		fp := ssh.FingerprintSHA256(key)
		if file == "" {
			return nil
		}
		b, err := os.ReadFile(file)
		if err == nil && len(strings.TrimSpace(string(b))) > 0 {
			if strings.TrimSpace(string(b)) != fp {
				return fmt.Errorf("SIDIK JARI HOST BERUBAH (tersimpan %s, diterima %s)", strings.TrimSpace(string(b)), fp)
			}
			return nil
		}
		log.Printf("sidik jari host %s disimpan: %s", host, fp)
		return os.WriteFile(file, []byte(fp+"\n"), 0o600)
	}
}

// keepAlive: SendRequest tanpa batas waktu menggantung selamanya bila jaringan berpindah/mati
// (mis. setelah mode pesawat), sehingga helper tidak pernah sadar dan tidak ada yang menyambung ulang.
// Batas ini menutup sambungan mati supaya Wait() kembali dan helper disambung ulang oleh aplikasi.
func keepAlive(c *ssh.Client) {
	limit := time.Duration(*fKeepAlive) * time.Second
	for {
		time.Sleep(15 * time.Second)
		done := make(chan error, 1)
		go func() {
			_, _, err := c.SendRequest("keepalive@openssh.com", true, nil)
			done <- err
		}()
		select {
		case err := <-done:
			if err != nil {
				log.Printf("keepalive gagal: %v", err)
				c.Close()
				return
			}
		case <-time.After(limit):
			log.Printf("keepalive gagal: timeout %s, sambungan dianggap mati", limit)
			c.Close()
			return
		}
	}
}

func dialChain() (net.Conn, error) {
	target := *fHost
	dest := target
	if *fConnect != "" {
		dest = *fConnect
	} else if *fProxy != "" {
		_, hp := splitProxyAuth(*fProxy)
		dest = hp
	}
	raw, err := dialAny(dest)
	if err != nil {
		return nil, err
	}
	var conn net.Conn = raw

	if *fTLS {
		sni := *fSNI
		if sni == "" {
			h, _, _ := net.SplitHostPort(target)
			sni = h
		}
		// Verifikasi sertifikat sengaja dimatikan (SNI bug host tidak cocok dengan sertifikat).
		// Keamanan dijaga oleh pemeriksaan sidik jari host SSH.
		tc := tls.Client(conn, &tls.Config{ServerName: sni, InsecureSkipVerify: true})
		_ = tc.SetDeadline(time.Now().Add(20 * time.Second))
		if err := tc.Handshake(); err != nil {
			raw.Close()
			return nil, fmt.Errorf("TLS: %w", err)
		}
		_ = tc.SetDeadline(time.Time{})
		conn = tc
		log.Printf("TLS ok: sni=%s versi=0x%x", sni, tc.ConnectionState().Version)
	} else {
		log.Printf("TLS: tidak dipakai")
	}

	bc := &bufConn{Conn: conn, r: bufio.NewReader(conn)}

	if *fPayload != "" {
		pl, err := os.ReadFile(*fPayload)
		if err != nil {
			raw.Close()
			return nil, err
		}
		h, p, _ := net.SplitHostPort(target)
		payloadReqs = len(reqLineRe.FindAllString(expandPayload(string(pl), h, p), -1))
		if err := sendPayload(bc, string(pl), h, p); err != nil {
			raw.Close()
			return nil, err
		}
		if err := readHTTPReply(bc); err != nil {
			raw.Close()
			return nil, err
		}
	} else if *fProxy != "" {
		auth, _ := splitProxyAuth(*fProxy)
		req := "CONNECT " + target + " HTTP/1.1\r\nHost: " + target + "\r\n"
		if auth != "" {
			req += "Proxy-Authorization: Basic " + base64.StdEncoding.EncodeToString([]byte(auth)) + "\r\n"
		}
		req += "\r\n"
		if _, err := bc.Write([]byte(req)); err != nil {
			raw.Close()
			return nil, err
		}
		if err := readHTTPReply(bc); err != nil {
			raw.Close()
			return nil, err
		}
	}
	return bc, nil
}

// dialAny: coba setiap alamat (dipisah koma) berurutan; kembalikan sambungan pertama yang berhasil.
func dialAny(list string) (net.Conn, error) {
	var lastErr error
	for _, a := range strings.Split(list, ",") {
		a = strings.TrimSpace(a)
		if a == "" {
			continue
		}
		c, err := net.DialTimeout("tcp", a, 8*time.Second)
		if err == nil {
			tuneTCP(c)
			log.Printf("tersambung ke %s", a)
			return c, nil
		}
		log.Printf("gagal dial %s: %v", a, err)
		lastErr = err
	}
	if lastErr == nil {
		lastErr = fmt.Errorf("tidak ada alamat tujuan")
	}
	return nil, lastErr
}

func splitProxyAuth(s string) (auth, hostport string) {
	if i := strings.LastIndex(s, "@"); i >= 0 {
		return s[:i], s[i+1:]
	}
	return "", s
}

func expandPayload(s, host, port string) string {
	r := strings.NewReplacer(
		"[crlf]", "\r\n", "[lf]", "\n", "[cr]", "\r",
		"[host_port]", net.JoinHostPort(host, port),
		"[host]", host, "[port]", port,
		"[protocol]", "HTTP/1.1",
		"\\r", "\r", "\\n", "\n",
	)
	return r.Replace(s)
}

func sendPayload(c net.Conn, raw, host, port string) error {
	exp := expandPayload(raw, host, port)
	shown := exp
	if len(shown) > 200 {
		shown = shown[:200] + "..."
	}
	log.Printf("payload dikirim (%d byte): %q", len(exp), shown)
	parts := strings.Split(exp, "[split]")
	for i, p := range parts {
		if p != "" {
			if _, err := c.Write([]byte(p)); err != nil {
				return err
			}
		}
		if i < len(parts)-1 {
			time.Sleep(300 * time.Millisecond)
		}
	}
	return nil
}

// readHTTPReply: baca balasan HTTP; terima 1xx/2xx. Jika yang datang langsung banner "SSH-",
// tidak ada header yang perlu dibaca. Jika payload berisi beberapa request, balasan non-2xx
// (mis. 301 dari CDN untuk request pertama) dilewati sampai balasan request terakhir.
func readHTTPReply(bc *bufConn) error {
	_ = bc.Conn.SetReadDeadline(time.Now().Add(15 * time.Second))
	defer bc.Conn.SetReadDeadline(time.Time{})
	skips := payloadReqs - 1
	n := 0
	for {
		if head, err := bc.r.Peek(4); err == nil && string(head) == "SSH-" {
			return nil
		}
		status, err := bc.r.ReadString('\n')
		if err != nil {
			return fmt.Errorf("tidak ada balasan HTTP (server menutup koneksi, TLS=%v): %w", *fTLS, err)
		}
		status = strings.TrimSpace(status)
		f := strings.Fields(status)
		if len(f) < 2 || !strings.HasPrefix(f[0], "HTTP/") {
			return fmt.Errorf("balasan bukan HTTP: %q", status)
		}
		n++
		code, _ := strconv.Atoi(f[1])
		var extra []string
		var clen int64
		chunked := false
		for {
			line, err := bc.r.ReadString('\n')
			if err != nil {
				return err
			}
			t := strings.TrimSpace(line)
			if t == "" {
				break
			}
			lt := strings.ToLower(t)
			switch {
			case strings.HasPrefix(lt, "location:") || strings.HasPrefix(lt, "server:"):
				extra = append(extra, t)
			case strings.HasPrefix(lt, "content-length:"):
				clen, _ = strconv.ParseInt(strings.TrimSpace(t[len("content-length:"):]), 10, 64)
			case strings.HasPrefix(lt, "transfer-encoding:") && strings.Contains(lt, "chunked"):
				chunked = true
			}
		}
		log.Printf("balasan payload/proxy: %s", status)
		if code >= 100 && code < 300 {
			return nil
		}
		if skips > 0 {
			skips--
			if err := discardBody(bc.r, clen, chunked); err != nil {
				return fmt.Errorf("ditolak: %s (gagal baca isi balasan: %v)", status, err)
			}
			continue
		}
		if len(extra) > 0 {
			return fmt.Errorf("ditolak: %s [%s] (r2: balasan ke-%d, payload %d request)", status, strings.Join(extra, " | "), n, payloadReqs)
		}
		return fmt.Errorf("ditolak: %s (r2: balasan ke-%d, payload %d request)", status, n, payloadReqs)
	}
}

func discardBody(r *bufio.Reader, clen int64, chunked bool) error {
	if chunked {
		for {
			line, err := r.ReadString('\n')
			if err != nil {
				return err
			}
			n, _ := strconv.ParseInt(strings.TrimSpace(strings.SplitN(line, ";", 2)[0]), 16, 64)
			if n == 0 {
				for {
					l, err := r.ReadString('\n')
					if err != nil {
						return err
					}
					if strings.TrimSpace(l) == "" {
						return nil
					}
				}
			}
			if _, err := io.CopyN(io.Discard, r, n+2); err != nil {
				return err
			}
		}
	}
	if clen > 0 {
		_, err := io.CopyN(io.Discard, r, clen)
		return err
	}
	return nil
}

// ---------- SOCKS5 (tanpa autentikasi, hanya CONNECT) ----------

// copyBufs: buffer salin dipakai ulang (32 KB = ukuran paket SSH maksimum) supaya GC tidak
// bekerja keras saat banyak alur pendek (video/web membuka puluhan sambungan).
var copyBufs = sync.Pool{New: func() any { b := make([]byte, 32*1024); return &b }}

func handleSocks(c net.Conn, pl *pool) {
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(15 * time.Second))
	buf := make([]byte, 262)
	if _, err := io.ReadFull(c, buf[:2]); err != nil || buf[0] != 5 {
		return
	}
	if _, err := io.ReadFull(c, buf[:int(buf[1])]); err != nil {
		return
	}
	c.Write([]byte{5, 0})
	if _, err := io.ReadFull(c, buf[:4]); err != nil || buf[0] != 5 {
		return
	}
	if buf[1] != 1 {
		c.Write([]byte{5, 7, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	var host string
	switch buf[3] {
	case 1:
		if _, err := io.ReadFull(c, buf[:4]); err != nil {
			return
		}
		host = net.IP(buf[:4]).String()
	case 3:
		if _, err := io.ReadFull(c, buf[:1]); err != nil {
			return
		}
		n := int(buf[0])
		if _, err := io.ReadFull(c, buf[:n]); err != nil {
			return
		}
		host = string(buf[:n])
	case 4:
		if _, err := io.ReadFull(c, buf[:16]); err != nil {
			return
		}
		host = net.IP(buf[:16]).String()
	default:
		return
	}
	if _, err := io.ReadFull(c, buf[:2]); err != nil {
		return
	}
	port := binary.BigEndian.Uint16(buf[:2])
	m := pl.pick()
	if m == nil {
		c.Write([]byte{5, 1, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	atomic.AddInt32(&m.active, 1)
	defer atomic.AddInt32(&m.active, -1)
	remote, err := m.c.Dial("tcp", net.JoinHostPort(host, strconv.Itoa(int(port))))
	if err != nil {
		if atomic.AddInt32(&fwdErrs, 1) <= 10 {
			log.Printf("forward %s:%d gagal: %v", host, port, err)
		}
		c.Write([]byte{5, 5, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	defer remote.Close()
	c.Write([]byte{5, 0, 0, 1, 0, 0, 0, 0, 0, 0})
	_ = c.SetDeadline(time.Time{})

	var wg sync.WaitGroup
	wg.Add(2)
	cp := func(dst io.Writer, src io.Reader) {
		defer wg.Done()
		bp := copyBufs.Get().(*[]byte)
		// Bungkus agar io.CopyBuffer tidak memakai WriterTo/ReaderFrom bawaan (buffer baru tiap alur).
		_, _ = io.CopyBuffer(struct{ io.Writer }{dst}, struct{ io.Reader }{src}, *bp)
		copyBufs.Put(bp)
		if cw, ok := dst.(interface{ CloseWrite() error }); ok {
			_ = cw.CloseWrite()
		}
	}
	go cp(remote, c)
	go cp(c, remote)
	wg.Wait()
}
