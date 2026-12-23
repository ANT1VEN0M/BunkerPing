package main

import (
	_ "embed"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"runtime"
	"strings"
	"sync"
	"time"
)

//go:embed web/index.html
var indexHTML []byte

type ConfigMeta struct {
	ID        string `json:"id"`
	Name      string `json:"name"`
	Endpoint  string `json:"endpoint"`
	Kind      string `json:"kind"`
	Source    string `json:"source"`
	CreatedAt int64  `json:"createdAt"`
	Amnezia   bool   `json:"amnezia"`
}

type App struct {
	store   *Store
	tunnel  *Tunnel
	version string
	heavy   sync.Mutex
}

func NewApp(store *Store, tunnel *Tunnel, version string) *App {
	return &App{store: store, tunnel: tunnel, version: version}
}

func metaOf(c StoredConfig) ConfigMeta {
	ep := c.Endpoint
	if ep == "" {
		if _, host, port := configEndpoint(c.Raw); host != "" && port > 0 {
			ep = endpointString(host, port)
		}
	}
	kind := c.Kind
	if kind == "" {
		kind = configKind(c.Raw)
	}
	return ConfigMeta{
		ID:        c.ID,
		Name:      c.Name,
		Endpoint:  ep,
		Kind:      kind,
		Source:    c.Source,
		CreatedAt: c.CreatedAt,
		Amnezia:   isAmneziaRaw(c.Raw),
	}
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func apiError(w http.ResponseWriter, status int, msg string) {
	writeJSON(w, status, map[string]string{"error": msg})
}

func decodeJSON(w http.ResponseWriter, r *http.Request, dst any) error {
	r.Body = http.MaxBytesReader(w, r.Body, 2<<20)
	dec := json.NewDecoder(r.Body)
	if err := dec.Decode(dst); err != nil {
		if errors.Is(err, io.EOF) {
			return errors.New("пустое тело запроса")
		}
		return errors.New("некорректный JSON запроса")
	}
	return nil
}

func isLoopbackHost(hostHeader string) bool {
	host := hostHeader
	if h, _, err := net.SplitHostPort(hostHeader); err == nil {
		host = h
	}
	host = strings.Trim(host, "[]")
	return host == "127.0.0.1" || host == "::1" || strings.EqualFold(host, "localhost")
}

func securityMiddleware(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !isLoopbackHost(r.Host) {
			http.Error(w, "forbidden", http.StatusForbidden)
			return
		}
		if origin := r.Header.Get("Origin"); origin != "" {
			u, err := url.Parse(origin)
			if err != nil || !isLoopbackHost(u.Host) {
				http.Error(w, "forbidden", http.StatusForbidden)
				return
			}
		}
		w.Header().Set("X-Content-Type-Options", "nosniff")
		w.Header().Set("X-Frame-Options", "DENY")
		w.Header().Set("Referrer-Policy", "no-referrer")
		if r.URL.Path == "/" || r.URL.Path == "/index.html" {
			w.Header().Set("Content-Security-Policy", "default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'")
		}
		if strings.HasPrefix(r.URL.Path, "/api/") {
			w.Header().Set("Cache-Control", "no-store")
		}
		next.ServeHTTP(w, r)
	})
}

func (a *App) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/", a.handleIndex)
	mux.HandleFunc("/index.html", a.handleIndex)
	mux.HandleFunc("/api/health", a.handleHealth)
	mux.HandleFunc("/api/state", a.handleState)
	mux.HandleFunc("/api/configs/import", a.handleImport)
	mux.HandleFunc("/api/configs/register-warp", a.handleRegisterWarp)
	mux.HandleFunc("/api/configs/select", a.handleSelectConfig)
	mux.HandleFunc("/api/configs/delete", a.handleDeleteConfig)
	mux.HandleFunc("/api/configs/export", a.handleExportConfig)
	mux.HandleFunc("/api/configs/optimize", a.handleOptimize)
	mux.HandleFunc("/api/services", a.handleServices)
	mux.HandleFunc("/api/ping", a.handlePing)
	mux.HandleFunc("/api/profiles/select", a.handleSelectProfile)
	mux.HandleFunc("/api/profiles/save", a.handleSaveProfile)
	mux.HandleFunc("/api/profiles/delete", a.handleDeleteProfile)
	mux.HandleFunc("/api/tunnel/connect", a.handleConnect)
	mux.HandleFunc("/api/tunnel/disconnect", a.handleDisconnect)
	mux.HandleFunc("/api/diagnostics", a.handleDiagnostics)
	return securityMiddleware(mux)
}

func (a *App) handleIndex(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	if r.URL.Path != "/" && r.URL.Path != "/index.html" {
		http.NotFound(w, r)
		return
	}
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	if r.Method == http.MethodGet {
		_, _ = w.Write(indexHTML)
	}
}

func (a *App) handleHealth(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		apiError(w, http.StatusMethodNotAllowed, "метод не поддерживается")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "version": a.version})
}

type stateResponse struct {
	Version           string        `json:"version"`
	Platform          string        `json:"platform"`
	Configs           []ConfigMeta  `json:"configs"`
	SelectedID        string        `json:"selectedId"`
	Profiles          []GameProfile `json:"profiles"`
	SelectedProfileID string        `json:"selectedProfileId"`
	Tunnel            TunnelStatus  `json:"tunnel"`
}

func (a *App) buildState() stateResponse {
	cfgs := a.store.Configs()
	metas := make([]ConfigMeta, 0, len(cfgs))
	for _, c := range cfgs {
		metas = append(metas, metaOf(c))
	}
	return stateResponse{
		Version:           a.version,
		Platform:          runtime.GOOS + "/" + runtime.GOARCH,
		Configs:           metas,
		SelectedID:        a.store.SelectedConfigID(),
		Profiles:          a.store.Profiles(),
		SelectedProfileID: a.store.SelectedProfileID(),
		Tunnel:            a.tunnel.Status(),
	}
}

func (a *App) handleState(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		apiError(w, http.StatusMethodNotAllowed, "метод не поддерживается")
		return
	}
	writeJSON(w, http.StatusOK, a.buildState())
}

func (a *App) handleImport(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		apiError(w, http.StatusMethodNotAllowed, "метод не поддерживается")
		return
	}
	var req struct {
		Raw  string `json:"raw"`
		Name string `json:"name"`
	}
	if err := decodeJSON(w, r, &req); err != nil {
		apiError(w, http.StatusBadRequest, err.Error())
		return
	}
	parsed, err := parseConfig(req.Raw)
	if err != nil {
		apiError(w, http.StatusBadRequest, "Ошибка конфига: "+formatError(err))
		return
	}
	name := strings.TrimSpace(req.Name)
	if name == "" {
		name = parsed.Name
	}
	if len(name) > 80 {
		name = name[:80]
	}
	cfg := StoredConfig{
		ID:        randomHex(16),
		Name:      name,
		Raw:       parsed.Raw,
		Source:    "import",
		CreatedAt: time.Now().UnixMilli(),
		Endpoint:  parsed.Endpoint,
		Kind:      parsed.Kind,
	}
	added, err := a.store.AddConfig(cfg)
	if err != nil {
		apiError(w, http.StatusInternalServerError, "Не удалось сохранить конфиг: "+formatError(err))
		return
	}
	_ = a.store.SelectConfig(added.ID)
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "config": metaOf(added), "state": a.buildState()})
}

func (a *App) handleRegisterWarp(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		apiError(w, http.StatusMethodNotAllowed, "метод не поддерживается")
		return
	}
	var req struct {
		Edge string `json:"edge"`
		Port int    `json:"port"`
	}
	if err := decodeJSON(w, r, &req); err != nil {
		apiError(w, http.StatusBadRequest, err.Error())
		return
	}
	if strings.TrimSpace(req.Edge) == "" {
		req.Edge = "188.114.96.1"
	}
	if req.Port <= 0 {
		req.Port = 880
	}
	cfg, err := registerWarp(req.Edge, req.Port)
	if err != nil {
		apiError(w, http.StatusBadGateway, formatError(err))
		return
	}
	added, err := a.store.AddConfig(cfg)
	if err != nil {
		apiError(w, http.StatusInternalServerError, "Не удалось сохранить конфиг: "+formatError(err))
		return
	}
	_ = a.store.SelectConfig(added.ID)
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "config": metaOf(added), "state": a.buildState()})
}

func (a *App) handleSelectConfig(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		apiError(w, http.StatusMethodNotAllowed, "метод не поддерживается")
		return
	}
	var req struct {
		ID string `json:"id"`
	}
	if err := decodeJSON(w, r, &req); err != nil {
		apiError(w, http.StatusBadRequest, err.Error())
		return
	}
	if err := a.store.SelectConfig(req.ID); err != nil {
		apiError(w, http.StatusNotFound, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "state": a.buildState()})
}

func (a *App) handleDeleteConfig(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		apiError(w, http.StatusMethodNotAllowed, "метод не поддерживается")
		return
	}
	var req struct {
		ID string `json:"id"`
	}
	if err := decodeJSON(w, r, &req); err != nil {
		apiError(w, http.StatusBadRequest, err.Error())
		return
	}
	if !a.store.DeleteConfig(req.ID) {
		apiError(w, http.StatusNotFound, "Конфиг не найден")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "state": a.buildState()})
}

func (a *App) handleExportConfig(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		apiError(w, http.StatusMethodNotAllowed, "метод не поддерживается")
		return
	}
	id := r.URL.Query().Get("id")
	cfg, ok := a.store.Config(id)
	if !ok {
		apiError(w, http.StatusNotFound, "Конфиг не найден")
		return
	}
	raw := cfg.Raw
	if r.URL.Query().Get("format") == "wg" {
		raw = stripAmneziaFields(raw)
	}
	filename := sanitizeFilename(cfg.Name) + ".conf"
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	w.Header().Set("Content-Disposition", `attachment; filename="`+filename+`"`)
	w.Header().Set("Cache-Control", "no-store")
	_, _ = w.Write([]byte(ensureTrailingNewline(raw)))
}

func (a *App) handleOptimize(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		apiError(w, http.StatusMethodNotAllowed, "метод не поддерживается")
		return
	}
	var req struct {
		ID string `json:"id"`
	}
	if err := decodeJSON(w, r, &req); err != nil {
		apiError(w, http.StatusBadRequest, err.Error())
		return
	}
	id := req.ID
	if id == "" {
		id = a.store.SelectedConfigID()
	}
	cfg, ok := a.store.Config(id)
	if !ok {
		apiError(w, http.StatusNotFound, "Сначала выберите или создайте конфиг")
		return
	}
	profile := a.store.SelectedProfile()
	a.heavy.Lock()
	result := optimizeConfig(cfg, profile)
	a.heavy.Unlock()
	type optimizeResponse struct {
		OptimizeResult
		Config *ConfigMeta   `json:"config,omitempty"`
		State  stateResponse `json:"state"`
	}
	resp := optimizeResponse{OptimizeResult: result}
	if result.Chosen != nil {
		added, err := a.store.AddConfig(*result.Chosen)
		if err != nil {
			apiError(w, http.StatusInternalServerError, "Не удалось сохранить оптимизированный конфиг: "+formatError(err))
			return
		}
		_ = a.store.SelectConfig(added.ID)
		meta := metaOf(added)
		resp.Config = &meta
	}
	resp.State = a.buildState()
	writeJSON(w, http.StatusOK, resp)
}

func (a *App) handleServices(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		apiError(w, http.StatusMethodNotAllowed, "метод не поддерживается")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"services": probeServices()})
}

func (a *App) handlePing(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		apiError(w, http.StatusMethodNotAllowed, "метод не поддерживается")
		return
	}
	var req struct {
		Target    string `json:"target"`
		ProfileID string `json:"profileId"`
	}
	if err := decodeJSON(w, r, &req); err != nil {
		apiError(w, http.StatusBadRequest, err.Error())
		return
	}
	target := strings.TrimSpace(req.Target)
	if target != "" {
		if !validTarget(target) {
			apiError(w, http.StatusBadRequest, "Некорректная цель")
			return
		}
		res := testTarget(target, 3)
		writeJSON(w, http.StatusOK, res)
		return
	}
	var targets []string
	if req.ProfileID != "" {
		found := false
		for _, p := range a.store.Profiles() {
			if p.ID == req.ProfileID {
				targets = p.Targets
				found = true
				break
			}
		}
		if !found {
			apiError(w, http.StatusNotFound, "Профиль не найден")
			return
		}
	} else {
		targets = a.store.SelectedProfile().Targets
	}
	if len(targets) == 0 {
		apiError(w, http.StatusBadRequest, "У профиля нет целей")
		return
	}
	var last PingResult
	for _, t := range targets {
		last = testTarget(t, 3)
		if last.OK() {
			writeJSON(w, http.StatusOK, last)
			return
		}
	}
	writeJSON(w, http.StatusOK, last)
}

func (a *App) handleSelectProfile(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		apiError(w, http.StatusMethodNotAllowed, "метод не поддерживается")
		return
	}
	var req struct {
		ID string `json:"id"`
	}
	if err := decodeJSON(w, r, &req); err != nil {
		apiError(w, http.StatusBadRequest, err.Error())
		return
	}
	if err := a.store.SelectProfile(req.ID); err != nil {
		apiError(w, http.StatusNotFound, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "state": a.buildState()})
}

func (a *App) handleSaveProfile(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		apiError(w, http.StatusMethodNotAllowed, "метод не поддерживается")
		return
	}
	var req struct {
		ID      string   `json:"id"`
		Name    string   `json:"name"`
		Targets []string `json:"targets"`
	}
	if err := decodeJSON(w, r, &req); err != nil {
		apiError(w, http.StatusBadRequest, err.Error())
		return
	}
	p, err := a.store.SaveProfile(req.ID, req.Name, req.Targets)
	if err != nil {
		apiError(w, http.StatusBadRequest, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "profile": p, "state": a.buildState()})
}

func (a *App) handleDeleteProfile(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		apiError(w, http.StatusMethodNotAllowed, "метод не поддерживается")
		return
	}
	var req struct {
		ID string `json:"id"`
	}
	if err := decodeJSON(w, r, &req); err != nil {
		apiError(w, http.StatusBadRequest, err.Error())
		return
	}
	if err := a.store.DeleteProfile(req.ID); err != nil {
		apiError(w, http.StatusBadRequest, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "state": a.buildState()})
}

func (a *App) handleConnect(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		apiError(w, http.StatusMethodNotAllowed, "метод не поддерживается")
		return
	}
	var req struct {
		ID string `json:"id"`
	}
	_ = decodeJSON(w, r, &req)
	id := req.ID
	if id == "" {
		id = a.store.SelectedConfigID()
	}
	cfg, ok := a.store.Config(id)
	if !ok {
		apiError(w, http.StatusBadRequest, "Сначала выберите или создайте конфиг")
		return
	}
	if err := a.tunnel.Connect(cfg); err != nil {
		apiError(w, http.StatusBadRequest, formatError(err))
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "state": a.buildState()})
}

func (a *App) handleDisconnect(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		apiError(w, http.StatusMethodNotAllowed, "метод не поддерживается")
		return
	}
	if err := a.tunnel.Disconnect(); err != nil {
		apiError(w, http.StatusBadRequest, formatError(err))
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "state": a.buildState()})
}

func (a *App) handleDiagnostics(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		apiError(w, http.StatusMethodNotAllowed, "метод не поддерживается")
		return
	}
	var selected *StoredConfig
	if cfg, ok := a.store.SelectedConfig(); ok {
		selected = &cfg
	}
	a.heavy.Lock()
	report := diagnosticReport(selected, a.tunnel.ToolSummary())
	a.heavy.Unlock()
	writeJSON(w, http.StatusOK, map[string]any{"report": report})
}

func newHTTPServer(addr string, handler http.Handler) *http.Server {
	return &http.Server{
		Addr:              addr,
		Handler:           handler,
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       120 * time.Second,
		WriteTimeout:      180 * time.Second,
	}
}

func listenLoopback(addr string) (net.Listener, string, error) {
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		return nil, "", err
	}
	return ln, fmt.Sprintf("http://%s/", ln.Addr().String()), nil
}
