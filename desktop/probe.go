package main

import (
	"encoding/binary"
	"fmt"
	"net"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

var warpPorts = []int{
	2408, 500, 1701, 4500, 880, 894, 988,
	854, 859, 864, 878, 890, 891, 903, 908, 928, 934, 939, 942, 943,
	945, 946, 955, 968, 987, 1002, 1010, 1014, 1018, 1070, 1074, 1180,
	1387, 1843, 2371, 2506, 3138, 3476, 3581, 3854, 4177, 4198, 4233,
	5279, 5956, 7103, 7152, 7156, 7281, 7559, 8319, 8742, 8854, 8886,
	443,
}

var warpPrefixes = []string{
	"188.114.96.", "188.114.97.", "188.114.98.", "188.114.99.",
	"162.159.192.", "162.159.195.",
	"8.6.112.", "8.34.70.", "8.34.146.", "8.35.211.",
	"8.39.125.", "8.39.204.", "8.39.214.", "8.47.69.",
}

var warpIPv6Prefixes = []string{
	"2606:4700:d0::a29f:c0",
	"2606:4700:d1::a29f:c0",
	"2606:4700:d0::a29f:c3",
	"2606:4700:d1::a29f:c3",
}

var priorityEndpoints = []string{
	"188.114.96.1:2408",
	"162.159.192.1:500",
	"8.39.125.1:880",
	"162.159.195.1:2408",
	"188.114.96.1:880",
	"8.34.70.1:500",
	"162.159.192.1:2408",
	"188.114.97.1:1701",
	"8.6.112.1:1701",
	"162.159.195.1:880",
	"8.47.69.1:4500",
	"188.114.96.1:500",
	"8.34.146.1:2408",
	"162.159.192.1:1701",
	"188.114.98.1:880",
	"8.35.211.1:1701",
	"162.159.195.1:500",
	"8.39.204.1:880",
	"8.39.214.1:500",
	"188.114.96.1:894",
	"[2606:4700:d0::a29f:c001]:2408",
	"[2606:4700:d1::a29f:c001]:500",
}

type Outcome struct {
	Host  string  `json:"host"`
	Port  int     `json:"port"`
	OK    bool    `json:"ok"`
	RTTMs float64 `json:"rttMs,omitempty"`
	Error string  `json:"error,omitempty"`
}

func (o Outcome) Endpoint() string {
	return endpointString(o.Host, o.Port)
}

func isWarpEndpointHost(host string) bool {
	h := strings.TrimSpace(strings.Trim(host, "[]"))
	if strings.EqualFold(h, "engage.cloudflareclient.com") {
		return true
	}
	if strings.Contains(h, ":") {
		lower := strings.ToLower(h)
		return strings.HasPrefix(lower, "2606:4700:d0::a29f:") ||
			strings.HasPrefix(lower, "2606:4700:d1::a29f:")
	}
	for _, p := range warpPrefixes {
		if strings.HasPrefix(h, p) {
			return true
		}
	}
	return strings.HasPrefix(h, "162.159.193.") || strings.HasPrefix(h, "162.159.204.")
}

func scanHosts(extra []string) []string {
	var out []string
	seen := map[string]bool{}
	add := func(h string) {
		if !seen[h] {
			seen[h] = true
			out = append(out, h)
		}
	}
	for _, h := range extra {
		if strings.TrimSpace(h) != "" {
			add(strings.TrimSpace(h))
		}
	}
	for _, p := range warpPrefixes {
		add(p + "1")
	}
	for _, p := range warpPrefixes {
		add(p + "2")
		add(p + "3")
	}
	for _, p := range warpPrefixes {
		add(p + strconv.Itoa(4+cryptoRandInt(251)))
	}
	for _, p := range warpIPv6Prefixes {
		add(p + "01")
		add(p + "02")
		add(p + fmt.Sprintf("%02x", 1+cryptoRandInt(254)))
	}
	return out
}

func candidateEndpoints(current string, limit int) []string {
	if limit <= 0 {
		limit = 1
	}
	var out []string
	seen := map[string]bool{}
	add := func(ep string) bool {
		if len(out) >= limit {
			return false
		}
		if !seen[ep] {
			seen[ep] = true
			out = append(out, ep)
		}
		return len(out) < limit
	}
	current = strings.TrimSpace(current)
	currentHost := ""
	if current != "" {
		host, portStr, err := splitEndpoint(current)
		if err == nil {
			if p, err := strconv.Atoi(portStr); err == nil && p > 0 && p <= 65535 {
				ep := endpointString(host, p)
				if !add(ep) {
					return out
				}
				if isWarpEndpointHost(host) {
					currentHost = host
				}
			}
		}
	}
	for _, ep := range priorityEndpoints {
		if !add(ep) {
			return out
		}
	}
	var extra []string
	if currentHost != "" {
		extra = append(extra, currentHost)
	}
	hosts := scanHosts(extra)
	for round := 0; round < len(warpPorts); round++ {
		for h := range hosts {
			port := warpPorts[(round+h)%len(warpPorts)]
			if !add(endpointString(hosts[h], port)) {
				return out
			}
		}
	}
	return out
}

func diagnosticsEndpoints(current string, limit int) []string {
	return candidateEndpoints(current, limit)
}

func describeProbeError(err error) string {
	if err == nil {
		return "нет ответа"
	}
	msg := strings.ToLower(err.Error())
	switch {
	case strings.Contains(msg, "connection refused"), strings.Contains(msg, "port unreachable"):
		return "UDP недоступен (ICMP)"
	case strings.Contains(msg, "unreachable"), strings.Contains(msg, "no route to host"):
		return "нет маршрута"
	case strings.Contains(msg, "permission"), strings.Contains(msg, "operation not permitted"), strings.Contains(msg, "access"):
		return "нет доступа"
	default:
		return "сетевая ошибка"
	}
}

func randomUint32() uint32 {
	return binary.LittleEndian.Uint32(cryptoRandBytes(4))
}

func probeEndpoint(parsed *Config, host string, port int, timeoutMs int) Outcome {
	priv, err := decodeWGKey(parsed.Interface["privatekey"])
	if err != nil {
		return Outcome{Host: host, Port: port, Error: "некорректный PrivateKey"}
	}
	peerPub, err := decodeWGKey(parsed.Peer["publickey"])
	if err != nil {
		return Outcome{Host: host, Port: port, Error: "некорректный PublicKey"}
	}
	sender := randomUint32()
	now := time.Now()
	packet, err := buildInitiation(priv, peerPub, sender, now.Unix(), int32(now.Nanosecond()), nil)
	if err != nil {
		return Outcome{Host: host, Port: port, Error: "ошибка сборки handshake"}
	}
	obf := buildObfuscationPackets(parsed.Interface)

	addr, err := net.ResolveUDPAddr("udp", net.JoinHostPort(host, strconv.Itoa(port)))
	if err != nil {
		return Outcome{Host: host, Port: port, Error: "некорректный endpoint"}
	}
	conn, err := net.DialUDP("udp", nil, addr)
	if err != nil {
		return Outcome{Host: host, Port: port, Error: describeProbeError(err)}
	}
	defer conn.Close()

	start := time.Now()
	deadline := start.Add(time.Duration(timeoutMs) * time.Millisecond)
	sendSeq := func(withObf bool) error {
		_ = conn.SetWriteDeadline(time.Now().Add(250 * time.Millisecond))
		if withObf {
			for _, p := range obf {
				if _, err := conn.Write(p); err != nil {
					return err
				}
			}
		}
		_, err := conn.Write(packet)
		return err
	}
	if err := sendSeq(true); err != nil {
		return Outcome{Host: host, Port: port, Error: describeProbeError(err)}
	}
	buf := make([]byte, 512)
	retried := false
	for {
		remaining := time.Until(deadline)
		if remaining <= 0 {
			return Outcome{Host: host, Port: port, Error: "таймаут"}
		}
		readTimeout := 450 * time.Millisecond
		if remaining < readTimeout {
			readTimeout = remaining
		}
		_ = conn.SetReadDeadline(time.Now().Add(readTimeout))
		n, err := conn.Read(buf)
		if err != nil {
			if ne, ok := err.(net.Error); ok && ne.Timeout() {
				left := time.Until(deadline)
				if !retried && left > 200*time.Millisecond {
					retried = true
					if e := sendSeq(false); e != nil {
						return Outcome{Host: host, Port: port, Error: describeProbeError(e)}
					}
					continue
				}
				return Outcome{Host: host, Port: port, Error: "таймаут"}
			}
			return Outcome{Host: host, Port: port, Error: describeProbeError(err)}
		}
		rtt := time.Since(start).Seconds() * 1000.0
		if n >= 92 && buf[0] == 2 {
			receiver := binary.LittleEndian.Uint32(buf[8:12])
			if receiver == sender {
				return Outcome{Host: host, Port: port, OK: true, RTTMs: rtt}
			}
		}
		if !retried && time.Until(deadline) > 250*time.Millisecond {
			retried = true
			if e := sendSeq(false); e != nil {
				return Outcome{Host: host, Port: port, Error: describeProbeError(e)}
			}
			continue
		}
		return Outcome{Host: host, Port: port, Error: "нет handshake response"}
	}
}

func probeEndpoints(parsed *Config, endpoints []string, timeoutMs, parallelism int, onProgress func(checked, total int)) []Outcome {
	if len(endpoints) == 0 {
		return nil
	}
	if parallelism < 1 {
		parallelism = 1
	}
	if parallelism > len(endpoints) {
		parallelism = len(endpoints)
	}
	results := make([]Outcome, len(endpoints))
	jobs := make(chan int)
	var wg sync.WaitGroup
	var checked int32
	for w := 0; w < parallelism; w++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for i := range jobs {
				ep := endpoints[i]
				host, portStr, err := splitEndpoint(ep)
				var out Outcome
				if err != nil {
					out = Outcome{Host: ep, Port: 0, Error: "некорректный endpoint"}
				} else if port, err := strconv.Atoi(portStr); err != nil || port < 1 || port > 65535 {
					out = Outcome{Host: host, Port: 0, Error: "некорректный endpoint"}
				} else {
					out = probeEndpoint(parsed, host, port, timeoutMs)
				}
				results[i] = out
				done := int(atomic.AddInt32(&checked, 1))
				if onProgress != nil {
					onProgress(done, len(endpoints))
				}
			}
		}()
	}
	for i := range endpoints {
		jobs <- i
	}
	close(jobs)
	wg.Wait()
	return results
}
