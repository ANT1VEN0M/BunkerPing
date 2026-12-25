package main

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"sort"
	"strings"
	"time"
)

var officialMasqueSNI = "consumer-masque.cloudflareclient.com"

func checkDNS(host string) string {
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	ips, err := net.DefaultResolver.LookupHost(ctx, host)
	if err != nil || len(ips) == 0 {
		return "не найден"
	}
	if len(ips) > 3 {
		ips = ips[:3]
	}
	return "OK (" + strings.Join(ips, ", ") + ")"
}

func checkHTTPS(host string) string {
	ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, "https://"+host+"/", nil)
	if err != nil {
		return "ошибка запроса"
	}
	req.Header.Set("User-Agent", "BunkerPing/0.5.2")
	client := &http.Client{Timeout: 4 * time.Second}
	start := time.Now()
	resp, err := client.Do(req)
	if err != nil {
		return describeNetworkError(err)
	}
	io.Copy(io.Discard, io.LimitReader(resp.Body, 64*1024))
	resp.Body.Close()
	return fmt.Sprintf("OK · HTTP %d · %.0f мс", resp.StatusCode, float64(time.Since(start).Milliseconds()))
}

func checkMasqueTLS(host, sni string) string {
	addr := net.JoinHostPort(host, "443")
	start := time.Now()
	dialer := &net.Dialer{Timeout: 3 * time.Second}
	rawConn, err := dialer.Dial("tcp", addr)
	if err != nil {
		return describeProbeError(err)
	}
	defer rawConn.Close()
	_ = rawConn.SetDeadline(time.Now().Add(4 * time.Second))
	tlsConn := tls.Client(rawConn, &tls.Config{ServerName: sni, InsecureSkipVerify: true, MinVersion: tls.VersionTLS12})
	if err := tlsConn.Handshake(); err != nil {
		return "TLS: " + shortNetError(err)
	}
	defer tlsConn.Close()
	return fmt.Sprintf("OK · %.0f мс", float64(time.Since(start).Milliseconds()))
}

func summarizeOutcomes(outcomes []Outcome) []string {
	okList := make([]Outcome, 0)
	errCount := map[string]int{}
	for _, o := range outcomes {
		if o.OK {
			okList = append(okList, o)
		} else {
			errCount[nonEmpty(o.Error, "нет ответа")]++
		}
	}
	sort.Slice(okList, func(i, j int) bool { return okList[i].RTTMs < okList[j].RTTMs })
	lines := []string{}
	if len(okList) > 0 {
		var best []string
		for i, o := range okList {
			if i >= 3 {
				break
			}
			best = append(best, fmt.Sprintf("%s — %.0f мс", o.Endpoint(), o.RTTMs))
		}
		lines = append(lines, fmt.Sprintf("  OK: %d из %d · лучшие: %s", len(okList), len(outcomes), strings.Join(best, ", ")))
	} else {
		lines = append(lines, fmt.Sprintf("  OK: 0 из %d", len(outcomes)))
	}
	if len(errCount) > 0 {
		var parts []string
		for k, v := range errCount {
			parts = append(parts, fmt.Sprintf("%s: %d", k, v))
		}
		sort.Strings(parts)
		lines = append(lines, "  Ошибки: "+strings.Join(parts, ", "))
	}
	return lines
}

func diagnosticReport(selected *StoredConfig, toolSummary string) string {
	var lines []string
	lines = append(lines, "DNS API WARP:")
	for _, h := range warpAPIHosts {
		lines = append(lines, "  "+h+": "+checkDNS(h))
	}
	lines = append(lines, "HTTPS API WARP:")
	for _, h := range warpAPIHosts {
		lines = append(lines, "  "+h+": "+checkHTTPS(h))
	}
	lines = append(lines, "TCP/TLS для MASQUE (443):")
	lines = append(lines, "  162.159.198.2 (офиц. SNI): "+checkMasqueTLS("162.159.198.2", officialMasqueSNI))
	lines = append(lines, "  162.159.198.2 (RU SNI): "+checkMasqueTLS("162.159.198.2", "yandex.ru"))
	lines = append(lines, "  162.159.198.1 (офиц. SNI): "+checkMasqueTLS("162.159.198.1", officialMasqueSNI))
	lines = append(lines, toolSummary)
	lines = append(lines, "", "Выход в интернет (Cloudflare meta):")
	if info, err := fetchEgressInfo(3500 * time.Millisecond); err != nil {
		lines = append(lines, "  нет данных: "+shortNetError(err))
	} else {
		lines = append(lines, "  "+info.Short())
		if info.City != "" {
			lines = append(lines, "  Город: "+info.City)
		}
		if info.ASN != "" || info.Organization != "" {
			lines = append(lines, "  Сеть: "+strings.TrimSpace(info.ASN+" "+info.Organization))
		}
		if info.SupercellBlocked() {
			lines = append(lines, "  Внимание: регион "+strings.ToUpper(info.Loc)+" — Supercell (Clash of Clans, Clash Royale, Brawl Stars и др.) блокирует РФ/РБ.")
			lines = append(lines, "  Для входа нужен зарубежный выход: импортируйте WireGuard/AmneziaWG-конфиг сервера вне РФ (VPS).")
		} else if info.RussianNode() {
			lines = append(lines, "  Внимание: трафик выходит через российский узел "+strings.ToUpper(info.Colo)+" — пинг в играх может оставаться высоким.")
		}
	}

	if selected == nil {
		lines = append(lines, "", "UDP-проверка: выберите WARP-конфиг (создайте «WARP бесплатно»).")
		return strings.Join(lines, "\n")
	}
	parsed, err := parseConfig(selected.Raw)
	if err != nil {
		lines = append(lines, "", "UDP-проверка: ошибка конфига: "+formatError(err))
		return strings.Join(lines, "\n")
	}
	if parsed.Host == "" || !isWarpEndpointHost(parsed.Host) {
		lines = append(lines, "", "UDP-проверка: выбранный конфиг не является WARP.")
		return strings.Join(lines, "\n")
	}
	endpoints := diagnosticsEndpoints(parsed.Endpoint, 64)
	if !isAmneziaRaw(selected.Raw) {
		lines = append(lines, "", fmt.Sprintf("UDP WireGuard (handshake, %d адресов):", len(endpoints)))
		outcomes := probeEndpoints(parsed, endpoints, 750, 32, nil)
		lines = append(lines, summarizeOutcomes(outcomes)...)
	}
	awgRaw := withAmneziaMask(selected.Raw, randomRUQuicI1())
	if awgParsed, err := parseConfig(awgRaw); err == nil {
		lines = append(lines, "", fmt.Sprintf("UDP AmneziaWG (QUIC RU SNI + junk, %d адресов):", len(endpoints)))
		outcomes := probeEndpoints(awgParsed, endpoints, 750, 32, nil)
		lines = append(lines, summarizeOutcomes(outcomes)...)
	}
	ep := ""
	if parsed.Endpoint != "" {
		ep = " · " + parsed.Endpoint
	}
	lines = append(lines, "", fmt.Sprintf("Выбран конфиг: %s (%s)%s", selected.Name, selected.Kind, ep))
	return strings.Join(lines, "\n")
}

type egressInfo struct {
	IP           string
	Loc          string
	Colo         string
	Warp         string
	City         string
	ASN          string
	Organization string
}

var russianColos = map[string]bool{
	"DME": true, "SVO": true, "VKO": true, "LED": true, "KJA": true, "SVX": true,
	"OVB": true, "KZN": true, "ROV": true, "AER": true, "KHV": true, "VVO": true,
	"UFA": true, "PEE": true, "KGD": true, "MMK": true,
}

func (e egressInfo) SupercellBlocked() bool {
	loc := strings.ToUpper(e.Loc)
	return loc == "RU" || loc == "BY"
}

// RussianNode сообщает, что трафик выходит через российский узел Cloudflare
// (даже если loc=FI/DE): из РФ WARP часто выходит через DME, и пинг до игр высокий.
func (e egressInfo) RussianNode() bool {
	return e.SupercellBlocked() || russianColos[strings.ToUpper(e.Colo)]
}

func (e egressInfo) Short() string {
	loc := strings.ToUpper(e.Loc)
	if loc == "" {
		loc = "??"
	}
	out := loc
	if e.Colo != "" {
		out += " · " + strings.ToUpper(e.Colo)
	}
	if e.Warp != "" {
		out += " · warp=" + e.Warp
	}
	return out
}

// fetchEgressInfo определяет реальный выходной регион и узел Cloudflare.
// Основной источник — speed.cloudflare.com/meta (country + colo.iata + город),
// запасной — cdn-cgi/trace. WARP из России/Беларуси часто отдаёт локальный
// loc=RU/BY или российский colo, поэтому без проверки нельзя обещать низкий пинг
// и обход геоблока Supercell.
func fetchEgressInfo(timeout time.Duration) (egressInfo, error) {
	deadline := time.Now().Add(timeout)
	type source struct {
		url     string
		referer string
		meta    bool
	}
	sources := []source{
		{"https://speed.cloudflare.com/meta", "https://speed.cloudflare.com", true},
		{"https://www.cloudflare.com/cdn-cgi/trace", "", false},
		{"https://1.1.1.1/cdn-cgi/trace", "", false},
	}
	var lastErr error
	for _, src := range sources {
		remain := time.Until(deadline)
		if remain < 400*time.Millisecond {
			break
		}
		if remain > 3*time.Second {
			remain = 3 * time.Second
		}
		ctx, cancel := context.WithTimeout(context.Background(), remain)
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, src.url, nil)
		if err != nil {
			cancel()
			lastErr = err
			continue
		}
		req.Header.Set("User-Agent", "BunkerPing/0.5.2")
		if src.referer != "" {
			req.Header.Set("Referer", src.referer)
		}
		resp, err := (&http.Client{Timeout: remain}).Do(req)
		if err != nil {
			cancel()
			lastErr = err
			continue
		}
		body, readErr := io.ReadAll(io.LimitReader(resp.Body, 8192))
		resp.Body.Close()
		cancel()
		if readErr != nil || resp.StatusCode < 200 || resp.StatusCode > 299 {
			lastErr = readErr
			continue
		}
		var info egressInfo
		if src.meta {
			info = parseEgressMeta(body)
		} else {
			info = parseEgressTrace(string(body))
		}
		if info.IP != "" || info.Loc != "" || info.Colo != "" {
			return info, nil
		}
		lastErr = fmt.Errorf("пустой ответ")
	}
	if lastErr == nil {
		lastErr = fmt.Errorf("нет ответа")
	}
	return egressInfo{}, lastErr
}

func parseEgressMeta(body []byte) egressInfo {
	var raw struct {
		ClientIP       string `json:"clientIp"`
		Country        string `json:"country"`
		City           string `json:"city"`
		Warp           string `json:"warp"`
		ASN            any    `json:"asn"`
		ASOrganization string `json:"asOrganization"`
		Colo           struct {
			IATA string `json:"iata"`
			City string `json:"city"`
		} `json:"colo"`
	}
	if json.Unmarshal(body, &raw) != nil {
		return egressInfo{}
	}
	asn := ""
	switch v := raw.ASN.(type) {
	case string:
		asn = v
	case float64:
		asn = fmt.Sprintf("%.0f", v)
	}
	return egressInfo{
		IP:           raw.ClientIP,
		Loc:          raw.Country,
		Colo:         raw.Colo.IATA,
		Warp:         raw.Warp,
		City:         raw.City,
		ASN:          asn,
		Organization: raw.ASOrganization,
	}
}

func parseEgressTrace(body string) egressInfo {
	kv := map[string]string{}
	for _, line := range strings.Split(body, "\n") {
		if idx := strings.IndexByte(line, '='); idx > 0 {
			kv[strings.TrimSpace(line[:idx])] = strings.TrimSpace(line[idx+1:])
		}
	}
	return egressInfo{IP: kv["ip"], Loc: kv["loc"], Colo: kv["colo"], Warp: kv["warp"]}
}
