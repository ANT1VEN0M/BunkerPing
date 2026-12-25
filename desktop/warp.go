package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"regexp"
	"strings"
	"time"
)

var warpAPIHosts = []string{"api.devices.cloudflare.com", "api.cloudflareclient.com"}
var warpAPIPaths = []string{"/v0a2158/reg", "/v0a3531/reg"}

type warpRegResponse struct {
	WarpEnabled bool `json:"warp_enabled"`
	Config      struct {
		Interface struct {
			Addresses struct {
				V4 string `json:"v4"`
				V6 string `json:"v6"`
			} `json:"addresses"`
		} `json:"interface"`
		Peers []struct {
			PublicKey string `json:"public_key"`
		} `json:"peers"`
	} `json:"config"`
}

type apiResult struct {
	ok   bool
	body []byte
	host string
	err  string
}

var whitespaceRe = regexp.MustCompile(`\s+`)

func describeNetworkError(err error) string {
	if err == nil {
		return "неизвестная ошибка"
	}
	msg := strings.ToLower(err.Error())
	switch {
	case strings.Contains(msg, "no such host"):
		return "DNS не нашёл API WARP"
	case strings.Contains(msg, "timeout"), strings.Contains(msg, "deadline exceeded"):
		return "таймаут соединения с API WARP"
	case strings.Contains(msg, "tls"), strings.Contains(msg, "certificate"), strings.Contains(msg, "x509"):
		return "ошибка TLS до API WARP"
	case strings.Contains(msg, "connection refused"):
		return "нет соединения с API WARP"
	case strings.Contains(msg, "context canceled"):
		return "запрос отменён"
	default:
		return "ошибка сети до API WARP"
	}
}

func doWarpPost(ctx context.Context, host, path string, body []byte) apiResult {
	url := "https://" + host + path
	client := &http.Client{Timeout: 4 * time.Second}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, url, bytes.NewReader(body))
	if err != nil {
		return apiResult{err: "некорректный запрос"}
	}
	req.Header.Set("Content-Type", "application/json; charset=UTF-8")
	req.Header.Set("User-Agent", "okhttp/3.12.1")
	req.Header.Set("Accept", "application/json")
	req.Header.Set("CF-Client-Version", "a-7.21-0721")
	resp, err := client.Do(req)
	if err != nil {
		return apiResult{err: describeNetworkError(err)}
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if err != nil {
		return apiResult{err: "обрыв ответа API WARP"}
	}
	if resp.StatusCode < 200 || resp.StatusCode > 299 {
		short := strings.TrimSpace(whitespaceRe.ReplaceAllString(string(data), " "))
		if len(short) > 120 {
			short = short[:120]
		}
		if short == "" {
			return apiResult{err: fmt.Sprintf("HTTP %d", resp.StatusCode)}
		}
		return apiResult{err: fmt.Sprintf("HTTP %d (%s)", resp.StatusCode, short)}
	}
	return apiResult{ok: true, body: data, host: host}
}

func isWarpEnabledBody(body []byte) bool {
	var r struct {
		WarpEnabled bool `json:"warp_enabled"`
	}
	if err := json.Unmarshal(body, &r); err != nil {
		return false
	}
	return r.WarpEnabled
}

func requestWarpRegistration(body []byte) (apiResult, error) {
	type target struct{ host, path string }
	var targets []target
	for _, h := range warpAPIHosts {
		for _, p := range warpAPIPaths {
			targets = append(targets, target{h, p})
		}
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	ch := make(chan apiResult, len(targets))
	for _, t := range targets {
		go func(t target) {
			res := doWarpPost(ctx, t.host, t.path, body)
			if !res.ok && res.err != "" {
				res.err = t.path + ": " + res.err
			}
			ch <- res
		}(t)
	}
	var errorsList []string
	var fallback *apiResult
	for pending := len(targets); pending > 0; pending-- {
		select {
		case res := <-ch:
			if res.ok {
				if isWarpEnabledBody(res.body) {
					return res, nil
				}
				if fallback == nil {
					copyRes := res
					fallback = &copyRes
				}
			} else if res.err != "" {
				errorsList = append(errorsList, res.host+res.err)
			}
		case <-ctx.Done():
			pending = 0
		}
	}
	if fallback != nil {
		return *fallback, nil
	}
	if len(errorsList) == 0 {
		return apiResult{}, errors.New("таймаут соединения с API WARP")
	}
	seen := map[string]bool{}
	var uniq []string
	for _, e := range errorsList {
		if !seen[e] {
			seen[e] = true
			uniq = append(uniq, e)
		}
	}
	return apiResult{}, errors.New(strings.Join(uniq, "; "))
}

func registerWarp(edgeHost string, port int) (StoredConfig, error) {
	edgeHost = strings.TrimSpace(edgeHost)
	if edgeHost == "" {
		edgeHost = "188.114.96.1"
	}
	if port <= 0 || port > 65535 {
		port = 880
	}
	priv, pub, err := generateX25519()
	if err != nil {
		return StoredConfig{}, errors.New("не удалось сгенерировать ключи")
	}
	pubB64 := base64.StdEncoding.EncodeToString(pub)
	privB64 := base64.StdEncoding.EncodeToString(priv)
	reqBody := map[string]any{
		"key":           pubB64,
		"install_id":    "",
		"fcm_token":     "",
		"tos":           time.Now().UTC().Format("2006-01-02T15:04:05.000Z"),
		"model":         "PC",
		"serial_number": randomHex(8),
		"key_type":      "curve25519",
		"tunnel_type":   "wireguard",
		"locale":        "en_US",
		"warp_enabled":  true,
	}
	body, err := json.Marshal(reqBody)
	if err != nil {
		return StoredConfig{}, errors.New("ошибка подготовки запроса")
	}
	var result apiResult
	var lastErr error
	for round := 0; round < 2; round++ {
		result, lastErr = requestWarpRegistration(body)
		if lastErr == nil {
			break
		}
		if round == 0 {
			time.Sleep(350 * time.Millisecond)
		}
	}
	if lastErr != nil {
		return StoredConfig{}, fmt.Errorf("Не удалось зарегистрировать WARP: %s. Проверьте доступ к %s", formatError(lastErr), strings.Join(warpAPIHosts, " / "))
	}
	var parsed warpRegResponse
	if err := json.Unmarshal(result.body, &parsed); err != nil {
		return StoredConfig{}, errors.New("Cloudflare вернул некорректный ответ")
	}
	if !parsed.WarpEnabled {
		return StoredConfig{}, errors.New("Cloudflare не включил WARP для нового устройства (warp_enabled=false)")
	}
	v4 := parsed.Config.Interface.Addresses.V4
	if v4 == "" {
		v4 = "172.16.0.2"
	}
	v6 := parsed.Config.Interface.Addresses.V6
	addr := v4 + "/32"
	if v6 != "" {
		addr += ", " + v6 + "/128"
	}
	if len(parsed.Config.Peers) == 0 || strings.TrimSpace(parsed.Config.Peers[0].PublicKey) == "" {
		return StoredConfig{}, errors.New("Cloudflare не вернул peer для WARP")
	}
	peerPub := parsed.Config.Peers[0].PublicKey
	endpoint := endpointString(edgeHost, port)
	var sb strings.Builder
	sb.WriteString("[Interface]\n")
	sb.WriteString("PrivateKey = " + privB64 + "\n")
	sb.WriteString("Address = " + addr + "\n")
	sb.WriteString("DNS = 1.1.1.1, 1.0.0.1\n")
	sb.WriteString("MTU = 1280\n")
	sb.WriteString("Jc = 4\n")
	sb.WriteString("Jmin = 40\n")
	sb.WriteString("Jmax = 70\n")
	sb.WriteString("S1 = 0\nS2 = 0\nS3 = 0\nS4 = 0\n")
	sb.WriteString("H1 = 1\nH2 = 2\nH3 = 3\nH4 = 4\n")
	sb.WriteString("I1 = " + randomRUQuicI1() + "\n")
	sb.WriteString("\n[Peer]\n")
	sb.WriteString("PublicKey = " + peerPub + "\n")
	sb.WriteString("AllowedIPs = 0.0.0.0/0, ::/0\n")
	sb.WriteString("Endpoint = " + endpoint + "\n")
	sb.WriteString("PersistentKeepalive = 15\n")
	raw := sb.String()
	if _, err := parseConfig(raw); err != nil {
		return StoredConfig{}, fmt.Errorf("сгенерированный конфиг некорректен: %s", formatError(err))
	}
	return StoredConfig{
		ID:        randomHex(16),
		Name:      "WARP auto",
		Raw:       raw,
		Source:    "warp-api",
		CreatedAt: time.Now().UnixMilli(),
		Endpoint:  endpoint,
		Kind:      "WARP",
	}, nil
}
