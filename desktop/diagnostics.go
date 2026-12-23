package main

import (
	"context"
	"crypto/tls"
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
	req.Header.Set("User-Agent", "BunkerPing/0.4.0")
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
