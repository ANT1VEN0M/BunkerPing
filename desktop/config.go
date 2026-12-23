package main

import (
	"encoding/base64"
	"errors"
	"fmt"
	"regexp"
	"strconv"
	"strings"
)

type Config struct {
	Raw       string
	Name      string
	Interface map[string]string
	Peer      map[string]string
	Peers     []map[string]string
	Endpoint  string
	Host      string
	Port      int
	Kind      string
	MTU       int
}

var (
	endpointRe    = regexp.MustCompile(`(?im)^(\s*Endpoint\s*=\s*).*$`)
	keepaliveRe   = regexp.MustCompile(`(?im)^(\s*PersistentKeepalive\s*=\s*).*$`)
	mtuRe         = regexp.MustCompile(`(?im)^(\s*MTU\s*=\s*).*$`)
	interfaceRe   = regexp.MustCompile(`(?im)^\s*\[Interface\]\s*$`)
	secretLineRe  = regexp.MustCompile(`(?i)(privatekey|publickey|presharedkey)\s*=\s*\S+`)
	validTokenRe  = regexp.MustCompile(`^[A-Za-z0-9_.:-]+$`)
	validTargetRe = regexp.MustCompile(`^[A-Za-z0-9_.:\-\[\]]+$`)
)

var awgManagedKeys = map[string]bool{
	"jc": true, "jmin": true, "jmax": true,
	"s1": true, "s2": true, "s3": true, "s4": true,
	"h1": true, "h2": true, "h3": true, "h4": true,
	"i1": true, "i2": true, "i3": true, "i4": true, "i5": true,
}

func atoiDefault(s string, def int) int {
	n, err := strconv.Atoi(strings.TrimSpace(s))
	if err != nil {
		return def
	}
	return n
}

func normalizeRaw(raw string) string {
	s := strings.ReplaceAll(raw, "\r\n", "\n")
	s = strings.ReplaceAll(s, "\r", "\n")
	return strings.TrimSpace(s)
}

func decodeWGKey(s string) ([]byte, error) {
	s = strings.TrimSpace(strings.Trim(s, `"`))
	if b, err := base64.StdEncoding.DecodeString(s); err == nil {
		return b, nil
	}
	if b, err := base64.RawStdEncoding.DecodeString(s); err == nil {
		return b, nil
	}
	return nil, errors.New("некорректный base64-ключ")
}

func splitEndpoint(endpoint string) (string, string, error) {
	e := strings.TrimSpace(strings.Trim(strings.TrimSpace(endpoint), `"`))
	if e == "" {
		return "", "", errors.New("Endpoint не указан")
	}
	if strings.HasPrefix(e, "[") {
		idx := strings.Index(e, "]")
		if idx <= 1 {
			return "", "", errors.New("некорректный IPv6-endpoint")
		}
		host := e[1:idx]
		port := strings.TrimPrefix(e[idx+1:], ":")
		if port == "" {
			port = "51820"
		}
		return host, port, nil
	}
	first := strings.Index(e, ":")
	last := strings.LastIndex(e, ":")
	if first > 0 && first == last {
		return e[:last], e[last+1:], nil
	}
	if strings.Count(e, ":") > 1 {
		// Bare IPv6 without brackets: default port.
		return e, "51820", nil
	}
	return e, "51820", nil
}

func endpointString(host string, port int) string {
	if strings.Contains(host, ":") {
		return "[" + host + "]:" + strconv.Itoa(port)
	}
	return host + ":" + strconv.Itoa(port)
}

func parseConfig(raw string) (*Config, error) {
	clean := normalizeRaw(raw)
	if clean == "" {
		return nil, errors.New("пустой конфиг")
	}
	iface := map[string]string{}
	var peers []map[string]string
	section := ""
	headerName := ""
	for _, line := range strings.Split(clean, "\n") {
		t := strings.TrimSpace(line)
		if t == "" {
			continue
		}
		if strings.HasPrefix(t, "#") || strings.HasPrefix(t, ";") {
			if headerName == "" && strings.Contains(strings.ToLower(t), "name") && strings.Contains(t, "=") {
				headerName = strings.TrimSpace(t[strings.Index(t, "=")+1:])
			}
			continue
		}
		if strings.HasPrefix(t, "[") && strings.HasSuffix(t, "]") {
			section = strings.ToLower(strings.TrimSpace(t[1 : len(t)-1]))
			if section == "peer" {
				peers = append(peers, map[string]string{})
			}
			continue
		}
		idx := strings.Index(t, "=")
		if idx < 0 {
			continue
		}
		key := strings.ToLower(strings.TrimSpace(t[:idx]))
		val := strings.TrimSpace(t[idx+1:])
		switch section {
		case "interface":
			iface[key] = val
		case "peer":
			if len(peers) == 0 {
				peers = append(peers, map[string]string{})
			}
			peers[len(peers)-1][key] = val
		}
	}
	if len(iface) == 0 {
		return nil, errors.New("нет секции [Interface]")
	}
	if len(peers) == 0 {
		return nil, errors.New("нет секции [Peer]")
	}
	priv, err := decodeWGKey(iface["privatekey"])
	if err != nil {
		return nil, fmt.Errorf("PrivateKey: %w", err)
	}
	if len(priv) != 32 {
		return nil, errors.New("PrivateKey должен быть 32 байта")
	}
	if strings.TrimSpace(iface["address"]) == "" {
		return nil, errors.New("в [Interface] не указан Address")
	}
	for i, p := range peers {
		pub, err := decodeWGKey(p["publickey"])
		if err != nil {
			return nil, fmt.Errorf("PublicKey peer %d: %w", i+1, err)
		}
		if len(pub) != 32 {
			return nil, fmt.Errorf("PublicKey peer %d должен быть 32 байта", i+1)
		}
	}
	peer := peers[0]
	endpoint := strings.TrimSpace(strings.Trim(peer["endpoint"], `"`))
	host, port := "", 0
	if endpoint != "" {
		hp, pp, err := splitEndpoint(endpoint)
		if err != nil {
			return nil, err
		}
		p, err := strconv.Atoi(pp)
		if err != nil || p < 1 || p > 65535 {
			return nil, errors.New("некорректный порт в Endpoint")
		}
		host, port = hp, p
	}
	kind := "WireGuard"
	if hasAmneziaFields(iface) {
		kind = "AmneziaWG"
	} else if isWarpEndpointHost(host) {
		kind = "WARP"
	}
	name := headerName
	if name == "" {
		name = "Конфиг"
	}
	mtu := atoiDefault(iface["mtu"], 0)
	return &Config{
		Raw:       ensureTrailingNewline(clean),
		Name:      name,
		Interface: iface,
		Peer:      peer,
		Peers:     peers,
		Endpoint:  endpoint,
		Host:      host,
		Port:      port,
		Kind:      kind,
		MTU:       mtu,
	}, nil
}

func hasAmneziaFields(iface map[string]string) bool {
	for _, k := range []string{"jc", "jmin", "jmax", "s1", "s2", "s3", "s4", "h1", "h2", "h3", "h4", "i1", "i2", "i3", "i4", "i5"} {
		if _, ok := iface[k]; ok {
			return true
		}
	}
	return false
}

func ensureTrailingNewline(s string) string {
	s = normalizeRaw(s)
	return s + "\n"
}

func formatError(err error) string {
	if err == nil {
		return ""
	}
	msg := err.Error()
	if msg == "" {
		msg = "неизвестная ошибка"
	}
	msg = secretLineRe.ReplaceAllString(msg, `${1} = ***`)
	if len(msg) > 500 {
		msg = msg[:500] + "…"
	}
	return msg
}

func withEndpoint(raw, endpoint string) string {
	clean := normalizeRaw(raw)
	if endpointRe.MatchString(clean) {
		clean = endpointRe.ReplaceAllStringFunc(clean, func(line string) string {
			m := endpointRe.FindStringSubmatch(line)
			if len(m) >= 2 {
				return m[1] + endpoint
			}
			return line
		})
	} else {
		clean += "\nEndpoint = " + endpoint
	}
	return ensureTrailingNewline(clean)
}

func withKeepalive(raw string, seconds int) string {
	clean := normalizeRaw(raw)
	line := "PersistentKeepalive = " + strconv.Itoa(seconds)
	if keepaliveRe.MatchString(clean) {
		clean = keepaliveRe.ReplaceAllStringFunc(clean, func(l string) string {
			m := keepaliveRe.FindStringSubmatch(l)
			if len(m) >= 2 {
				return m[1] + strconv.Itoa(seconds)
			}
			return l
		})
	} else {
		clean += "\n" + line
	}
	return ensureTrailingNewline(clean)
}

func withMtu(raw string, mtu int) string {
	clean := normalizeRaw(raw)
	if mtuRe.MatchString(clean) {
		clean = mtuRe.ReplaceAllStringFunc(clean, func(l string) string {
			m := mtuRe.FindStringSubmatch(l)
			if len(m) >= 2 {
				return m[1] + strconv.Itoa(mtu)
			}
			return l
		})
	} else if interfaceRe.MatchString(clean) {
		replaced := false
		clean = interfaceRe.ReplaceAllStringFunc(clean, func(l string) string {
			if replaced {
				return l
			}
			replaced = true
			return l + "\nMTU = " + strconv.Itoa(mtu)
		})
	} else {
		clean += "\nMTU = " + strconv.Itoa(mtu)
	}
	return ensureTrailingNewline(clean)
}

func quickInterface(raw string) map[string]string {
	iface := map[string]string{}
	section := ""
	for _, line := range strings.Split(normalizeRaw(raw), "\n") {
		t := strings.TrimSpace(line)
		if t == "" || strings.HasPrefix(t, "#") || strings.HasPrefix(t, ";") {
			continue
		}
		if strings.HasPrefix(t, "[") && strings.HasSuffix(t, "]") {
			section = strings.ToLower(strings.TrimSpace(t[1 : len(t)-1]))
			continue
		}
		if section != "interface" {
			continue
		}
		idx := strings.Index(t, "=")
		if idx < 0 {
			continue
		}
		iface[strings.ToLower(strings.TrimSpace(t[:idx]))] = strings.TrimSpace(t[idx+1:])
	}
	return iface
}

func isAmneziaRaw(raw string) bool {
	return hasAmneziaFields(quickInterface(raw))
}

func applyAmnezia(raw, i1Spec string, replaceExisting bool) string {
	clean := normalizeRaw(raw)
	if !replaceExisting && isAmneziaRaw(clean) {
		if strings.TrimSpace(quickInterface(clean)["i1"]) != "" {
			return ensureTrailingNewline(clean)
		}
	}
	lines := strings.Split(clean, "\n")
	ifaceIdx := -1
	peerIdx := len(lines)
	for i, l := range lines {
		t := strings.TrimSpace(l)
		if ifaceIdx < 0 && strings.EqualFold(t, "[Interface]") {
			ifaceIdx = i
		}
		if ifaceIdx >= 0 && strings.EqualFold(t, "[Peer]") {
			peerIdx = i
			break
		}
	}
	if ifaceIdx < 0 {
		return ensureTrailingNewline(clean)
	}
	var kept []string
	for i, l := range lines {
		if i > ifaceIdx && i < peerIdx {
			key := strings.ToLower(strings.TrimSpace(strings.SplitN(l, "=", 2)[0]))
			if strings.Contains(l, "=") && awgManagedKeys[key] {
				continue
			}
		}
		kept = append(kept, l)
	}
	// Recompute interface index after removals.
	ifaceIdx = -1
	for i, l := range kept {
		if strings.EqualFold(strings.TrimSpace(l), "[Interface]") {
			ifaceIdx = i
			break
		}
	}
	if ifaceIdx < 0 {
		return ensureTrailingNewline(clean)
	}
	block := []string{
		"Jc = 4",
		"Jmin = 40",
		"Jmax = 70",
		"S1 = 0",
		"S2 = 0",
		"S3 = 0",
		"S4 = 0",
		"H1 = 1",
		"H2 = 2",
		"H3 = 3",
		"H4 = 4",
		"I1 = " + i1Spec,
	}
	out := make([]string, 0, len(kept)+len(block))
	out = append(out, kept[:ifaceIdx+1]...)
	out = append(out, block...)
	out = append(out, kept[ifaceIdx+1:]...)
	return ensureTrailingNewline(strings.Join(out, "\n"))
}

func withAmneziaObfuscation(raw string) string {
	return applyAmnezia(raw, randomRUQuicI1(), false)
}

func withAmneziaMask(raw, i1Spec string) string {
	return applyAmnezia(raw, i1Spec, true)
}

// stripAmneziaFields removes AmneziaWG-only options for standard WireGuard tools.
func stripAmneziaFields(raw string) string {
	lines := strings.Split(normalizeRaw(raw), "\n")
	section := ""
	out := make([]string, 0, len(lines))
	for _, l := range lines {
		t := strings.TrimSpace(l)
		if strings.HasPrefix(t, "[") && strings.HasSuffix(t, "]") {
			section = strings.ToLower(strings.TrimSpace(t[1 : len(t)-1]))
			out = append(out, l)
			continue
		}
		if section == "interface" && strings.Contains(l, "=") {
			key := strings.ToLower(strings.TrimSpace(strings.SplitN(l, "=", 2)[0]))
			if awgManagedKeys[key] {
				continue
			}
		}
		out = append(out, l)
	}
	return ensureTrailingNewline(strings.Join(out, "\n"))
}

func configKind(raw string) string {
	c, err := parseConfig(raw)
	if err != nil {
		return "WireGuard"
	}
	return c.Kind
}

func configEndpoint(raw string) (string, string, int) {
	c, err := parseConfig(raw)
	if err != nil {
		return "", "", 0
	}
	return c.Endpoint, c.Host, c.Port
}

func sanitizeFilename(name string) string {
	name = strings.TrimSpace(name)
	var b strings.Builder
	for _, r := range name {
		switch {
		case r >= 'a' && r <= 'z', r >= 'A' && r <= 'Z', r >= '0' && r <= '9', r == '-', r == '_', r == '.':
			b.WriteRune(r)
		case r == ' ':
			b.WriteByte('_')
		}
	}
	res := strings.Trim(b.String(), "._-")
	if res == "" {
		res = "bunkerping"
	}
	if len(res) > 64 {
		res = res[:64]
	}
	return res
}

func validTarget(t string) bool {
	t = strings.TrimSpace(t)
	if t == "" || len(t) > 200 {
		return false
	}
	host, port, err := splitEndpoint(t)
	if err != nil || !validTargetRe.MatchString(t) {
		return false
	}
	p, err := strconv.Atoi(port)
	return (host != "" || t == "") && err == nil && p >= 1 && p <= 65535
}
