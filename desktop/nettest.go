package main

import (
	"context"
	"errors"
	"math"
	"net"
	"os/exec"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"
)

type PingResult struct {
	Target   string   `json:"target"`
	Host     string   `json:"host"`
	Port     int      `json:"port"`
	AvgMs    *float64 `json:"avgMs"`
	MinMs    *float64 `json:"minMs"`
	MaxMs    *float64 `json:"maxMs"`
	JitterMs *float64 `json:"jitterMs"`
	LossPct  int      `json:"lossPct"`
	Method   string   `json:"method"`
	Error    string   `json:"error,omitempty"`
}

func (p PingResult) OK() bool { return p.AvgMs != nil }

type ServiceStatus struct {
	ID     string   `json:"id"`
	Name   string   `json:"name"`
	Host   string   `json:"host"`
	Port   int      `json:"port"`
	OK     *bool    `json:"ok"`
	PingMs *float64 `json:"pingMs"`
	Error  string   `json:"error,omitempty"`
}

type serviceDef struct {
	id, name, host string
	port           int
}

var defaultServices = []serviceDef{
	{"telegram", "Telegram", "api.telegram.org", 443},
	{"instagram", "Instagram", "www.instagram.com", 443},
	{"youtube", "YouTube", "www.youtube.com", 443},
	{"gemini", "Gemini", "gemini.google.com", 443},
}

func parseTarget(target string) (string, int) {
	t := strings.TrimSpace(target)
	if strings.HasPrefix(t, "[") {
		if end := strings.Index(t, "]"); end > 0 {
			host := t[1:end]
			port := 443
			if rest := strings.TrimPrefix(t[end+1:], ":"); rest != "" {
				if p, err := strconv.Atoi(rest); err == nil && p > 0 && p <= 65535 {
					port = p
				}
			}
			return host, port
		}
	}
	first := strings.Index(t, ":")
	last := strings.LastIndex(t, ":")
	if first > 0 && first == last {
		host := t[:last]
		if p, err := strconv.Atoi(t[last+1:]); err == nil && p > 0 && p <= 65535 {
			return host, p
		}
		return host, 443
	}
	return t, 443
}

func makePingResult(target, host string, port int, samples []float64, attempts int, method, errMsg string) PingResult {
	if len(samples) == 0 {
		if errMsg == "" {
			errMsg = "Нет ответа"
		}
		return PingResult{Target: target, Host: host, Port: port, LossPct: 100, Method: method, Error: errMsg}
	}
	var sum float64
	minV, maxV := samples[0], samples[0]
	for _, s := range samples {
		sum += s
		if s < minV {
			minV = s
		}
		if s > maxV {
			maxV = s
		}
	}
	avg := sum / float64(len(samples))
	jitter := 0.0
	if len(samples) > 1 {
		var vsum float64
		for _, s := range samples {
			d := s - avg
			vsum += d * d
		}
		jitter = math.Sqrt(vsum / float64(len(samples)))
	}
	den := attempts
	if den < len(samples) {
		den = len(samples)
	}
	loss := 0
	if den > 0 {
		loss = (den - len(samples)) * 100 / den
	}
	if loss < 0 {
		loss = 0
	}
	if loss > 100 {
		loss = 100
	}
	return PingResult{
		Target: target, Host: host, Port: port,
		AvgMs: &avg, MinMs: &minV, MaxMs: &maxV, JitterMs: &jitter,
		LossPct: loss, Method: method,
	}
}

func testTCP(host string, port, attempts int) PingResult {
	target := net.JoinHostPort(host, strconv.Itoa(port))
	if port == 443 {
		if !strings.Contains(host, ":") {
			target = host + ":443"
		}
	}
	var samples []float64
	lastError := ""
	addr := net.JoinHostPort(host, strconv.Itoa(port))
	for i := 0; i < attempts; i++ {
		start := time.Now()
		conn, err := net.DialTimeout("tcp", addr, 1400*time.Millisecond)
		if err != nil {
			lastError = shortNetError(err)
			continue
		}
		_ = conn.Close()
		samples = append(samples, time.Since(start).Seconds()*1000.0)
	}
	return makePingResult(target, host, port, samples, attempts, "TCP:"+strconv.Itoa(port), lastError)
}

func shortNetError(err error) string {
	if err == nil {
		return ""
	}
	msg := strings.ToLower(err.Error())
	var dnsErr *net.DNSError
	if errors.As(err, &dnsErr) {
		return "DNS не нашёл хост"
	}
	if strings.Contains(msg, "timeout") || strings.Contains(msg, "deadline exceeded") {
		return "таймаут"
	}
	if strings.Contains(msg, "refused") {
		return "соединение отклонено"
	}
	if strings.Contains(msg, "unreachable") {
		return "нет маршрута"
	}
	return "нет соединения"
}

var pingTimeRe = regexp.MustCompile(`(?i)time[=<]\s*([0-9.]+)\s*ms`)

func testICMP(host string, attempts int) PingResult {
	count := attempts
	if count < 1 {
		count = 1
	}
	if count > 5 {
		count = 5
	}
	ctx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
	defer cancel()
	var args []string
	switch runtime.GOOS {
	case "windows":
		args = []string{"-n", strconv.Itoa(count), "-w", "1000", host}
	case "darwin":
		args = []string{"-c", strconv.Itoa(count), "-W", "1000", host}
	default:
		args = []string{"-c", strconv.Itoa(count), "-W", "1", host}
	}
	out, err := exec.CommandContext(ctx, "ping", args...).CombinedOutput()
	var samples []float64
	for _, m := range pingTimeRe.FindAllSubmatch(out, -1) {
		if v, err := strconv.ParseFloat(string(m[1]), 64); err == nil {
			samples = append(samples, v)
		}
	}
	errMsg := ""
	if len(samples) == 0 {
		if ctx.Err() != nil {
			errMsg = "ICMP недоступен"
		} else if err != nil {
			errMsg = "ICMP недоступен"
		} else {
			errMsg = "ICMP недоступен"
		}
	}
	return makePingResult(host, host, 0, samples, attempts, "ICMP", errMsg)
}

func testHost(host string, port, attempts int) PingResult {
	tcp := testTCP(host, port, attempts)
	if tcp.AvgMs != nil {
		return tcp
	}
	icmp := testICMP(host, attempts)
	if icmp.AvgMs != nil {
		icmp.Target = net.JoinHostPort(host, strconv.Itoa(port))
		if port == 443 && !strings.Contains(host, ":") {
			icmp.Target = host + ":443"
		}
		icmp.Port = port
		return icmp
	}
	return tcp
}

func testTarget(target string, attempts int) PingResult {
	host, port := parseTarget(target)
	if host == "" {
		return makePingResult(target, host, port, nil, attempts, "—", "цель не указана")
	}
	return testHost(host, port, attempts)
}

func probeServices() []ServiceStatus {
	out := make([]ServiceStatus, len(defaultServices))
	var wg sync.WaitGroup
	for i, svc := range defaultServices {
		wg.Add(1)
		go func(i int, svc serviceDef) {
			defer wg.Done()
			res := testTCP(svc.host, svc.port, 3)
			st := ServiceStatus{ID: svc.id, Name: svc.name, Host: svc.host, Port: svc.port}
			if res.AvgMs != nil {
				ok := true
				st.OK = &ok
				st.PingMs = res.AvgMs
			} else {
				ok := false
				st.OK = &ok
				st.Error = res.Error
			}
			out[i] = st
		}(i, svc)
	}
	wg.Wait()
	return out
}
