package main

import (
	"bytes"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func testKey(t *testing.T, fill byte) string {
	t.Helper()
	b := bytes.Repeat([]byte{fill}, 32)
	return base64.StdEncoding.EncodeToString(b)
}

func sampleWGConfig() string {
	priv := base64.StdEncoding.EncodeToString(bytes.Repeat([]byte{0x11}, 32))
	peer := base64.StdEncoding.EncodeToString(bytes.Repeat([]byte{0x22}, 32))
	return "[Interface]\nPrivateKey = " + priv + "\nAddress = 172.16.0.2/32\nDNS = 1.1.1.1\n\n[Peer]\nPublicKey = " + peer + "\nAllowedIPs = 0.0.0.0/0, ::/0\nEndpoint = 188.114.96.1:880\n"
}

func TestBlake2sVectors(t *testing.T) {
	cases := map[string]string{
		"":    "69217a3079908094e11121d042354a7c1f55b6482ca1a51e1b250dfd1ed0eef9",
		"abc": "508c5e8c327c14e2e1a72ba34eeb452f37458b209ed63a294d999b4c86675982",
	}
	for in, want := range cases {
		got := hex.EncodeToString(blake2sSum([]byte(in), 32, nil))
		if got != want {
			t.Fatalf("blake2s(%q) = %s, want %s", in, got, want)
		}
	}
	// Keyed BLAKE2s-256("", key=00..1f)
	key := make([]byte, 32)
	for i := range key {
		key[i] = byte(i)
	}
	got := hex.EncodeToString(blake2sSum(nil, 32, key))
	if got != "48a8997da407876b3d79c0d92325ad3b89cbb754d86ab71aee047ad345fd2c49" {
		t.Fatalf("keyed blake2s = %s", got)
	}
}

func TestChaCha20Poly1305RFC8439(t *testing.T) {
	key, _ := hex.DecodeString("808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f")
	nonce, _ := hex.DecodeString("070000004041424344454647")
	aad, _ := hex.DecodeString("50515253c0c1c2c3c4c5c6c7")
	plain := []byte("Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it.")
	wantCT, _ := hex.DecodeString("d31a8d34648e60db7b86afbc53ef7ec2a4aded51296e08fea9e2b5a736ee62d63dbea45e8ca9671282fafb69da92728b1a71de0a9e060b2905d6a5b67ecd3b3692ddbd7f2d778b8c9803aee328091b58fab324e4fad675945585808b4831d7bc3ff4def08e4b7a9de576d26586cec64b6116")
	wantTag, _ := hex.DecodeString("1ae10b594f09e26a7e902ecbd0600691")
	sealed := chacha20Poly1305Seal(key, nonce, plain, aad)
	if len(sealed) != len(wantCT)+16 {
		t.Fatalf("sealed len = %d", len(sealed))
	}
	if !bytes.Equal(sealed[:len(wantCT)], wantCT) {
		t.Fatalf("ciphertext mismatch:\n got %x\nwant %x", sealed[:len(wantCT)], wantCT)
	}
	if !bytes.Equal(sealed[len(wantCT):], wantTag) {
		t.Fatalf("tag mismatch: got %x want %x", sealed[len(wantCT):], wantTag)
	}
}

func TestX25519AndInitiation(t *testing.T) {
	priv, pub, err := generateX25519()
	if err != nil {
		t.Fatal(err)
	}
	if len(priv) != 32 || len(pub) != 32 {
		t.Fatalf("bad key sizes %d/%d", len(priv), len(pub))
	}
	peerPriv, peerPub, err := generateX25519()
	if err != nil {
		t.Fatal(err)
	}
	shared1, err := x25519Shared(priv, peerPub)
	if err != nil {
		t.Fatal(err)
	}
	shared2, err := x25519Shared(peerPriv, pub)
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(shared1, shared2) {
		t.Fatal("ECDH shared secrets differ")
	}
	msg, err := buildInitiation(priv, peerPub, 42, time.Now().Unix(), 0, nil)
	if err != nil {
		t.Fatal(err)
	}
	if len(msg) != 148 {
		t.Fatalf("initiation length = %d, want 148", len(msg))
	}
	if msg[0] != 1 {
		t.Fatalf("message type = %d, want 1", msg[0])
	}
}

func TestParseConfigAndAmnezia(t *testing.T) {
	if _, err := parseConfig("garbage"); err == nil {
		t.Fatal("expected error for garbage config")
	}
	cfg, err := parseConfig(sampleWGConfig())
	if err != nil {
		t.Fatal(err)
	}
	if cfg.Host != "188.114.96.1" || cfg.Port != 880 || cfg.Endpoint != "188.114.96.1:880" {
		t.Fatalf("unexpected endpoint %+v", cfg)
	}
	if cfg.Kind == "" {
		t.Fatal("kind empty")
	}
	awg := withAmneziaMask(cfg.Raw, "random-ru-quic-i1")
	if !isAmneziaRaw(awg) {
		t.Fatalf("expected Amnezia config, got:\n%s", awg)
	}
	awgCfg, err := parseConfig(awg)
	if err != nil {
		t.Fatalf("amnezia parse: %v", err)
	}
	if awgCfg.Kind == cfg.Kind {
		t.Fatalf("kind did not change: %s", awgCfg.Kind)
	}
	stripped := stripAmneziaFields(awg)
	if isAmneziaRaw(stripped) {
		t.Fatalf("strip failed:\n%s", stripped)
	}
	withEp := withEndpoint(awg, "162.159.192.1:500")
	if !strings.Contains(withEp, "Endpoint = 162.159.192.1:500") {
		t.Fatalf("withEndpoint failed:\n%s", withEp)
	}
	if !strings.Contains(withAmneziaMask(awg, "random-ru-quic-i1"), "I1 = ") {
		t.Fatal("I1 missing")
	}
}

func TestCandidateEndpoints(t *testing.T) {
	list := candidateEndpoints("188.114.96.1:880", 64)
	if len(list) == 0 || len(list) > 64 {
		t.Fatalf("unexpected list size %d", len(list))
	}
	if list[0] != "188.114.96.1:880" {
		t.Fatalf("current endpoint should be first, got %s", list[0])
	}
	seen := map[string]bool{}
	for _, ep := range list {
		if seen[ep] {
			t.Fatalf("duplicate endpoint %s", ep)
		}
		seen[ep] = true
	}
	host, port, err := splitEndpoint(list[len(list)-1])
	if err != nil || host == "" || port == "" {
		t.Fatalf("bad endpoint %q: %v", list[len(list)-1], err)
	}
}

func TestStoreEncryptionAndCRUD(t *testing.T) {
	dir := t.TempDir()
	s, err := NewStore(dir)
	if err != nil {
		t.Fatal(err)
	}
	raw := sampleWGConfig()
	cfg, err := s.AddConfig(StoredConfig{ID: "c1", Name: "test", Raw: raw})
	if err != nil {
		t.Fatal(err)
	}
	if cfg.Kind == "" || cfg.Endpoint == "" {
		t.Fatalf("metadata not filled: %+v", cfg)
	}
	// File on disk must not contain plaintext private key or config name.
	sealed, err := os.ReadFile(filepath.Join(dir, "store.enc"))
	if err != nil {
		t.Fatal(err)
	}
	if bytes.Contains(sealed, []byte("PrivateKey")) || bytes.Contains(sealed, []byte("c1")) {
		t.Fatal("store.enc leaks plaintext")
	}
	st, err := os.Stat(filepath.Join(dir, "store.key"))
	if err != nil {
		t.Fatal(err)
	}
	if st.Mode().Perm() != 0o600 {
		t.Fatalf("key mode = %o", st.Mode().Perm())
	}
	// Reopen.
	s2, err := NewStore(dir)
	if err != nil {
		t.Fatal(err)
	}
	got, ok := s2.Config("c1")
	if !ok || !strings.Contains(got.Raw, "PrivateKey") {
		t.Fatalf("config did not persist: ok=%v", ok)
	}
	if !s2.DeleteConfig("c1") {
		t.Fatal("delete failed")
	}
	if _, ok := s2.Config("c1"); ok {
		t.Fatal("config still present after delete")
	}
	if s2.SelectedConfigID() != "" {
		t.Fatalf("selected not cleared: %s", s2.SelectedConfigID())
	}
	// Corrupt key handling.
	if err := os.WriteFile(filepath.Join(dir, "store.key"), []byte("short"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := NewStore(dir); err == nil {
		t.Fatal("expected error for corrupt key")
	}
}

func TestStoreProfiles(t *testing.T) {
	s, err := NewStore(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	if len(s.Profiles()) < 16 {
		t.Fatalf("expected default profiles, got %d", len(s.Profiles()))
	}
	p, err := s.SaveProfile("", "Мой профиль", []string{"1.1.1.1:443", "8.8.8.8:443"})
	if err != nil {
		t.Fatal(err)
	}
	if err := s.SelectProfile(p.ID); err != nil {
		t.Fatal(err)
	}
	if s.SelectedProfile().ID != p.ID {
		t.Fatal("profile not selected")
	}
	if _, err := s.SaveProfile(p.ID, "Обновлён", []string{"1.1.1.1:443"}); err != nil {
		t.Fatal(err)
	}
	if err := s.DeleteProfile(p.ID); err != nil {
		t.Fatal(err)
	}
	if err := s.DeleteProfile("freefire"); err == nil {
		t.Fatal("default profile must not be deletable")
	}
	if _, err := s.SaveProfile("", "x", []string{"bad target!"}); err == nil {
		t.Fatal("expected invalid target error")
	}
}

func TestHTTPAPI(t *testing.T) {
	dir := t.TempDir()
	store, err := NewStore(dir)
	if err != nil {
		t.Fatal(err)
	}
	app := NewApp(store, NewTunnel(dir), appVersion)
	srv := httptest.NewServer(app.Handler())
	defer srv.Close()

	get := func(path string) (*http.Response, []byte) {
		resp, err := http.Get(srv.URL + path)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		var buf bytes.Buffer
		_, _ = buf.ReadFrom(resp.Body)
		return resp, buf.Bytes()
	}
	post := func(path string, body any) (*http.Response, []byte) {
		b, _ := json.Marshal(body)
		resp, err := http.Post(srv.URL+path, "application/json", bytes.NewReader(b))
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		var buf bytes.Buffer
		_, _ = buf.ReadFrom(resp.Body)
		return resp, buf.Bytes()
	}

	resp, body := get("/")
	if resp.StatusCode != 200 || !bytes.Contains(body, []byte("BunkerPing")) {
		t.Fatalf("index: %d", resp.StatusCode)
	}
	if csp := resp.Header.Get("Content-Security-Policy"); csp == "" {
		t.Fatal("missing CSP")
	}

	resp, body = get("/api/state")
	if resp.StatusCode != 200 {
		t.Fatalf("state status %d", resp.StatusCode)
	}
	var st stateResponse
	if err := json.Unmarshal(body, &st); err != nil {
		t.Fatal(err)
	}
	if st.Version != appVersion || len(st.Configs) != 0 || len(st.Profiles) < 16 {
		t.Fatalf("unexpected state: %+v", st)
	}

	resp, body = post("/api/configs/import", map[string]string{"raw": sampleWGConfig(), "name": "Тест"})
	if resp.StatusCode != 200 {
		t.Fatalf("import status %d: %s", resp.StatusCode, body)
	}
	if bytes.Contains(body, []byte("PrivateKey")) {
		t.Fatal("state response leaks raw config")
	}
	var imp struct {
		OK     bool       `json:"ok"`
		Config ConfigMeta `json:"config"`
		State  stateResponse
	}
	if err := json.Unmarshal(body, &imp); err != nil {
		t.Fatal(err)
	}
	if !imp.OK || imp.Config.ID == "" || len(imp.State.Configs) != 1 {
		t.Fatalf("unexpected import response: %s", body)
	}
	id := imp.Config.ID

	resp, body = get("/api/configs/export?id=" + id)
	if resp.StatusCode != 200 || !bytes.Contains(body, []byte("PrivateKey")) {
		t.Fatalf("export failed: %d", resp.StatusCode)
	}
	if resp.Header.Get("Cache-Control") != "no-store" {
		t.Fatal("export must be no-store")
	}

	resp, body = post("/api/configs/import", map[string]string{"raw": "not a config"})
	if resp.StatusCode != 400 {
		t.Fatalf("invalid import should fail, got %d: %s", resp.StatusCode, body)
	}

	resp, body = post("/api/profiles/save", map[string]any{"name": "Local", "targets": []string{"1.1.1.1:443"}})
	if resp.StatusCode != 200 {
		t.Fatalf("profile save failed %d: %s", resp.StatusCode, body)
	}

	// Ping against a local TCP listener.
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			_ = c.Close()
		}
	}()
	resp, body = post("/api/ping", map[string]string{"target": ln.Addr().String()})
	if resp.StatusCode != 200 {
		t.Fatalf("ping status %d: %s", resp.StatusCode, body)
	}
	var pr PingResult
	if err := json.Unmarshal(body, &pr); err != nil {
		t.Fatal(err)
	}
	if !pr.OK() {
		t.Fatalf("local TCP ping failed: %+v", pr)
	}

	resp, body = post("/api/configs/delete", map[string]string{"id": id})
	if resp.StatusCode != 200 {
		t.Fatalf("delete failed %d: %s", resp.StatusCode, body)
	}
	resp, _ = post("/api/configs/delete", map[string]string{"id": id})
	if resp.StatusCode != 404 {
		t.Fatalf("second delete should be 404, got %d", resp.StatusCode)
	}
	resp, _ = get("/api/configs/export?id=nope")
	if resp.StatusCode != 404 {
		t.Fatalf("missing export should be 404, got %d", resp.StatusCode)
	}
}

func TestSecurityMiddleware(t *testing.T) {
	dir := t.TempDir()
	store, _ := NewStore(dir)
	app := NewApp(store, NewTunnel(dir), appVersion)
	h := app.Handler()

	req := httptest.NewRequest("GET", "http://evil.example/api/state", nil)
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Code != http.StatusForbidden {
		t.Fatalf("non-loopback Host allowed: %d", rec.Code)
	}

	req = httptest.NewRequest("POST", "http://127.0.0.1:47821/api/configs/import", strings.NewReader(`{"raw":"x"}`))
	req.Header.Set("Origin", "https://evil.example")
	rec = httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Code != http.StatusForbidden {
		t.Fatalf("cross-origin allowed: %d", rec.Code)
	}
}

func TestTunnelStatusNoPanic(t *testing.T) {
	tun := NewTunnel(t.TempDir())
	st := tun.Status()
	if st.Connected {
		t.Fatal("fresh tunnel should not be connected")
	}
	if !strings.Contains(tun.ToolSummary(), "WireGuard") {
		t.Fatalf("tool summary: %s", tun.ToolSummary())
	}
	if err := tun.Disconnect(); err != nil {
		// On systems without wg-quick this may error; must not panic.
		t.Logf("disconnect: %v", err)
	}
}

func TestRandomHelpers(t *testing.T) {
	b := cryptoRandBytes(32)
	if len(b) != 32 || bytes.Equal(b, make([]byte, 32)) {
		t.Fatal("cryptoRandBytes failed")
	}
	if n := cryptoRandInt(5); n < 0 || n >= 5 {
		t.Fatalf("cryptoRandInt = %d", n)
	}
	if _, err := rand.Read(make([]byte, 1)); err != nil {
		t.Fatal(err)
	}
	spec := randomRUQuicI1()
	if !strings.HasPrefix(spec, "<b ") {
		t.Fatalf("unexpected I1 spec: %s", spec)
	}
	pkts := buildObfuscationPackets(map[string]string{"i1": spec, "jc": "3", "jmin": "40", "jmax": "70", "s1": "15", "s2": "20", "h1": "1", "h2": "2", "h3": "3", "h4": "4"})
	if len(pkts) < 4 {
		t.Fatalf("expected I1 + 3 junk packets, got %d", len(pkts))
	}
}

func TestProfileLegacyUpgradeAndSupercellTargets(t *testing.T) {
	defaults := defaultProfiles()
	legacy := []GameProfile{
		{ID: "clashofclans", Name: "Clash of Clans", Targets: []string{"www.clashofclans.com:443", "1.1.1.1:443"}},
		{ID: "freefire", Name: "Free Fire", Targets: []string{"ff.garena.com:443", "1.1.1.1:443", "8.8.8.8:443"}},
		{ID: "custom", Name: "Мой", Targets: []string{"example.com:443"}},
	}
	merged := mergeProfiles(legacy, defaults)
	byID := map[string]GameProfile{}
	for _, p := range merged {
		byID[p.ID] = p
	}
	coc := byID["clashofclans"]
	foundGame := false
	foundID := false
	for _, target := range coc.Targets {
		if target == "game.clashofclans.com:9339" {
			foundGame = true
		}
		if target == "id.supercell.com:443" {
			foundID = true
		}
	}
	if !foundGame || !foundID {
		t.Fatalf("legacy clashofclans not upgraded: %v", coc.Targets)
	}
	if byID["custom"].Name != "Мой" {
		t.Fatal("custom profile must be preserved")
	}
	if _, ok := byID["supercellid"]; !ok {
		t.Fatal("new supercellid profile missing")
	}
	if !isSupercellProfile("clashofclans") || isSupercellProfile("freefire") {
		t.Fatal("supercell profile detection broken")
	}
	// Пользовательскую правку встроенного профиля не перезаписываем.
	customized := []GameProfile{{ID: "clashofclans", Name: "Clash of Clans", Targets: []string{"example.com:443"}}}
	merged2 := mergeProfiles(customized, defaults)
	if merged2[0].Targets[0] != "example.com:443" {
		t.Fatal("customized built-in profile overwritten")
	}
}

func TestEgressMetaParsing(t *testing.T) {
	body := []byte(`{"clientIp":"203.0.113.7","asOrganization":"Cloudflare WARP","asn":13335,"country":"FI","city":"Helsinki","colo":{"iata":"ARN"},"warp":"on"}`)
	info := parseEgressMeta(body)
	if info.IP != "203.0.113.7" || info.Loc != "FI" || info.Colo != "ARN" || info.City != "Helsinki" || info.ASN != "13335" || info.Organization != "Cloudflare WARP" {
		t.Fatalf("unexpected meta egress: %+v", info)
	}
	if info.SupercellBlocked() || info.RussianNode() {
		t.Fatal("FI/ARN must not be flagged as Russian")
	}
	ru := parseEgressMeta([]byte(`{"clientIp":"1.2.3.4","country":"FI","colo":{"iata":"DME"}}`))
	if !ru.RussianNode() || ru.SupercellBlocked() {
		t.Fatalf("FI/DME must be Russian node but not Supercell blocked: %+v", ru)
	}
}

func TestEgressTraceParsing(t *testing.T) {
	body := "fl=1\nh=www.cloudflare.com\nip=203.0.113.7\nts=1\nvisit_scheme=https\nuag=x\ncolo=DME\nsliver=none\nhttp=http/2\nloc=RU\ntls=TLSv1.3\nsni=plaintext\nwarp=on\n"
	info := parseEgressTrace(body)
	if info.Loc != "RU" || info.Colo != "DME" || info.Warp != "on" || info.IP != "203.0.113.7" {
		t.Fatalf("unexpected egress: %+v", info)
	}
	if !info.SupercellBlocked() {
		t.Fatal("RU must be flagged as Supercell blocked")
	}
	if got := info.Short(); got != "RU · DME · warp=on" {
		t.Fatalf("unexpected short: %q", got)
	}
	if parseEgressTrace("loc=DE\ncolo=FRA\n").SupercellBlocked() {
		t.Fatal("DE must not be flagged")
	}
}
