package main

import (
	"context"
	"errors"
	"fmt"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"time"
)

const tunnelIface = "bp0"

type TunnelStatus struct {
	Connected  bool   `json:"connected"`
	Interface  string `json:"interface"`
	Tool       string `json:"tool"`
	CanConnect bool   `json:"canConnect"`
	Hint       string `json:"hint"`
}

type Tunnel struct {
	mu          sync.Mutex
	dir         string
	activeIface string
	activeTool  string
}

func NewTunnel(dataDir string) *Tunnel {
	dir := filepath.Join(dataDir, "tunnels")
	_ = os.MkdirAll(dir, 0o700)
	_ = os.Chmod(dir, 0o700)
	return &Tunnel{dir: dir}
}

func (t *Tunnel) confPath() string {
	return filepath.Join(t.dir, tunnelIface+".conf")
}

func findWireGuardExe() string {
	candidates := []string{}
	if pf := os.Getenv("ProgramFiles"); pf != "" {
		candidates = append(candidates, filepath.Join(pf, "WireGuard", "wireguard.exe"))
	}
	if pf := os.Getenv("ProgramFiles(x86)"); pf != "" {
		candidates = append(candidates, filepath.Join(pf, "WireGuard", "wireguard.exe"))
	}
	if local := os.Getenv("LOCALAPPDATA"); local != "" {
		candidates = append(candidates, filepath.Join(local, "Programs", "WireGuard", "wireguard.exe"))
	}
	for _, c := range candidates {
		if st, err := os.Stat(c); err == nil && !st.IsDir() {
			return c
		}
	}
	if p, err := exec.LookPath("wireguard.exe"); err == nil {
		return p
	}
	return ""
}

func isRoot() bool {
	if runtime.GOOS == "windows" {
		return true
	}
	return os.Geteuid() == 0
}

func (t *Tunnel) tools() (wgQuick, awgQuick, winExe string) {
	if runtime.GOOS == "windows" {
		return "", "", findWireGuardExe()
	}
	if p, err := exec.LookPath("wg-quick"); err == nil {
		wgQuick = p
	}
	if p, err := exec.LookPath("awg-quick"); err == nil {
		awgQuick = p
	}
	return
}

func (t *Tunnel) interfaceExists(name string) bool {
	if name == "" {
		return false
	}
	_, err := net.InterfaceByName(name)
	return err == nil
}

func (t *Tunnel) refreshActiveLocked() bool {
	if t.activeIface == "" {
		return false
	}
	if runtime.GOOS == "windows" {
		// WireGuard service is tracked by our own install/uninstall calls.
		return true
	}
	if t.interfaceExists(t.activeIface) {
		return true
	}
	t.activeIface = ""
	t.activeTool = ""
	return false
}

func (t *Tunnel) Status() TunnelStatus {
	t.mu.Lock()
	defer t.mu.Unlock()
	connected := t.refreshActiveLocked()
	wgQuick, awgQuick, winExe := t.tools()
	available := false
	toolName := ""
	switch runtime.GOOS {
	case "windows":
		available = winExe != ""
		toolName = "WireGuard для Windows"
	default:
		if awgQuick != "" {
			toolName = "awg-quick"
		} else if wgQuick != "" {
			toolName = "wg-quick"
		}
		available = wgQuick != "" || awgQuick != ""
	}
	hint := ""
	if !available {
		if runtime.GOOS == "windows" {
			hint = "Установите WireGuard для Windows или экспортируйте .conf и импортируйте его вручную."
		} else {
			hint = "Установите wireguard-tools (wg-quick) или amneziawg-tools (awg-quick), либо экспортируйте .conf."
		}
	} else if !connected && !isRoot() {
		hint = "Для запуска туннеля нужны права root: запустите приложение через sudo."
	}
	st := TunnelStatus{Connected: connected, CanConnect: available, Tool: toolName, Hint: hint}
	if connected {
		st.Interface = t.activeIface
		st.Tool = t.activeTool
	}
	return st
}

func (t *Tunnel) ToolSummary() string {
	if runtime.GOOS == "windows" {
		if findWireGuardExe() != "" {
			return "WireGuard на ПК: найден (wireguard.exe)"
		}
		return "WireGuard на ПК: не найден — доступен экспорт .conf"
	}
	wgQuick, awgQuick, _ := t.tools()
	var parts []string
	if wgQuick != "" {
		parts = append(parts, "wg-quick")
	}
	if awgQuick != "" {
		parts = append(parts, "awg-quick")
	}
	if len(parts) == 0 {
		return "WireGuard на ПК: не найден (wg-quick/awg-quick) — доступен экспорт .conf"
	}
	s := "WireGuard на ПК: найден (" + strings.Join(parts, ", ") + ")"
	if !isRoot() {
		s += " · для подключения нужен root"
	}
	return s
}

func sanitizeCommandOutput(out []byte) string {
	s := strings.TrimSpace(string(out))
	s = secretLineRe.ReplaceAllString(s, `${1} = ***`)
	s = strings.ReplaceAll(s, "\r", " ")
	s = strings.ReplaceAll(s, "\n", " | ")
	if len(s) > 400 {
		s = s[:400] + "…"
	}
	return s
}

func runCmd(timeout time.Duration, name string, args ...string) (string, error) {
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	cmd := exec.CommandContext(ctx, name, args...)
	out, err := cmd.CombinedOutput()
	sanitized := sanitizeCommandOutput(out)
	if ctx.Err() == context.DeadlineExceeded {
		return sanitized, errors.New("команда не завершилась вовремя")
	}
	if err != nil {
		if sanitized != "" {
			return sanitized, errors.New(sanitized)
		}
		return "", errors.New("команда завершилась с ошибкой")
	}
	return sanitized, nil
}

func (t *Tunnel) Connect(cfg StoredConfig) error {
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.refreshActiveLocked() {
		return fmt.Errorf("туннель уже активен (%s). Сначала отключите его.", t.activeIface)
	}
	if _, err := parseConfig(cfg.Raw); err != nil {
		return fmt.Errorf("некорректный конфиг: %s", formatError(err))
	}
	raw := cfg.Raw
	confPath := t.confPath()
	var toolName, toolPath string

	if runtime.GOOS == "windows" {
		winExe := findWireGuardExe()
		if winExe == "" {
			return errors.New("WireGuard для Windows не найден. Установите его с wireguard.com или экспортируйте .conf.")
		}
		raw = stripAmneziaFields(raw)
		if err := writeAtomic(confPath, []byte(ensureTrailingNewline(raw)), 0o600); err != nil {
			return errors.New("не удалось записать конфиг туннеля")
		}
		if _, err := runCmd(25*time.Second, winExe, "/installtunnelservice", confPath); err != nil {
			return fmt.Errorf("WireGuard: %v", err)
		}
		toolName = "WireGuard для Windows"
		toolPath = winExe
	} else {
		wgQuick, awgQuick, _ := t.tools()
		if wgQuick == "" && awgQuick == "" {
			return errors.New("wg-quick/awg-quick не найден. Установите wireguard-tools или amneziawg-tools, либо экспортируйте .conf.")
		}
		useAWG := isAmneziaRaw(raw) && awgQuick != ""
		if useAWG {
			toolName = "awg-quick"
			toolPath = awgQuick
		} else {
			toolName = "wg-quick"
			toolPath = wgQuick
			if toolPath == "" {
				toolPath = awgQuick
				toolName = "awg-quick"
			}
			raw = stripAmneziaFields(raw)
		}
		if err := writeAtomic(confPath, []byte(ensureTrailingNewline(raw)), 0o600); err != nil {
			return errors.New("не удалось записать конфиг туннеля")
		}
		abs, _ := filepath.Abs(confPath)
		if _, err := runCmd(25*time.Second, toolPath, "up", abs); err != nil {
			msg := err.Error()
			lower := strings.ToLower(msg)
			if strings.Contains(lower, "permission denied") || strings.Contains(lower, "operation not permitted") {
				return errors.New("нужны права root: запустите BunkerPing через sudo")
			}
			return fmt.Errorf("%s up: %v", toolName, err)
		}
	}
	t.activeIface = tunnelIface
	t.activeTool = toolName
	_ = toolPath
	return nil
}

func (t *Tunnel) Disconnect() error {
	t.mu.Lock()
	defer t.mu.Unlock()
	iface := tunnelIface
	if t.activeIface != "" {
		iface = t.activeIface
	}
	confPath := t.confPath()
	var err error
	if runtime.GOOS == "windows" {
		winExe := findWireGuardExe()
		if winExe == "" {
			err = errors.New("WireGuard для Windows не найден")
		} else {
			_, err = runCmd(25*time.Second, winExe, "/uninstalltunnelservice", iface)
		}
	} else {
		wgQuick, awgQuick, _ := t.tools()
		use := t.activeTool
		if use == "awg-quick" && awgQuick != "" {
			_, err = runCmd(25*time.Second, awgQuick, "down", confPath)
		} else if wgQuick != "" {
			_, err = runCmd(25*time.Second, wgQuick, "down", confPath)
		} else if awgQuick != "" {
			_, err = runCmd(25*time.Second, awgQuick, "down", confPath)
		} else {
			err = errors.New("wg-quick/awg-quick не найден")
		}
		if err != nil && !t.interfaceExists(iface) {
			// Interface is already down; treat as success.
			err = nil
		}
	}
	if err != nil {
		lower := strings.ToLower(err.Error())
		if strings.Contains(lower, "permission denied") || strings.Contains(lower, "operation not permitted") {
			return errors.New("нужны права root: запустите BunkerPing через sudo")
		}
		return fmt.Errorf("не удалось отключить туннель: %v", err)
	}
	t.activeIface = ""
	t.activeTool = ""
	_ = os.Remove(confPath)
	return nil
}
