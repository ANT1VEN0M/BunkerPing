package main

import (
	"fmt"
	"sort"
	"strings"
	"time"
)

type OptimizeCandidate struct {
	Endpoint string  `json:"endpoint"`
	Host     string  `json:"host"`
	Port     int     `json:"port"`
	OK       bool    `json:"ok"`
	RTTMs    float64 `json:"rttMs,omitempty"`
	Error    string  `json:"error,omitempty"`
	Selected bool    `json:"selected,omitempty"`
}

type OptimizeResult struct {
	BaseName       string              `json:"baseName"`
	DirectPing     *PingResult         `json:"directPing,omitempty"`
	Candidates     []OptimizeCandidate `json:"candidates"`
	Chosen         *StoredConfig       `json:"-"`
	ChosenEndpoint string              `json:"chosenEndpoint,omitempty"`
	Message        string              `json:"message"`
}

const lowPingBandMs = 12.0

func optimizeConfig(base StoredConfig, profile GameProfile) OptimizeResult {
	parsed, err := parseConfig(base.Raw)
	if err != nil {
		return OptimizeResult{BaseName: base.Name, Message: "Ошибка конфига: " + formatError(err)}
	}
	baseRoot := strings.TrimSpace(strings.SplitN(base.Name, " · ", 2)[0])
	if baseRoot == "" {
		baseRoot = base.Name
	}
	res := OptimizeResult{BaseName: baseRoot}
	if len(profile.Targets) > 0 {
		r := testTarget(profile.Targets[0], 3)
		res.DirectPing = &r
	}
	isWarp := parsed.Host != "" && isWarpEndpointHost(parsed.Host)

	if !isWarp {
		host, port := parsed.Host, parsed.Port
		var rtt PingResult
		if host == "" || port <= 0 {
			rtt = makePingResult(parsed.Endpoint, host, port, nil, 3, "—", "Endpoint не указан")
		} else {
			rtt = testHost(host, port, 3)
		}
		ep := parsed.Endpoint
		if ep == "" && host != "" && port > 0 {
			ep = endpointString(host, port)
		}
		cand := OptimizeCandidate{Endpoint: ep, Host: host, Port: port, OK: rtt.OK(), RTTMs: valueOrZero(rtt.AvgMs), Error: rtt.Error}
		res.Candidates = []OptimizeCandidate{cand}
		if rtt.OK() {
			raw := withKeepalive(base.Raw, 10)
			kind := base.Kind
			if kind == "" {
				kind = configKind(raw)
			}
			res.Candidates[0].Selected = true
			res.Chosen = &StoredConfig{
				ID:        randomHex(16),
				Name:      baseRoot + " · auto",
				Raw:       raw,
				Source:    "auto",
				CreatedAt: time.Now().UnixMilli(),
				Endpoint:  ep,
				Kind:      kind,
			}
			res.ChosenEndpoint = ep
			res.Message = fmt.Sprintf("Сервер %s ответил: %.1f мс. Применён keepalive 10 с.", ep, valueOrZero(rtt.AvgMs))
		} else {
			res.Message = fmt.Sprintf("Сервер %s не ответил: %s", ep, nonEmpty(rtt.Error, "нет ответа"))
		}
		return res
	}

	endpoints := candidateEndpoints(parsed.Endpoint, 192)
	rawIsAmnezia := isAmneziaRaw(base.Raw)
	activeRaw := base.Raw
	method := "WG-handshake"
	var outcomes []Outcome
	if rawIsAmnezia {
		method = "AmneziaWG-handshake"
		outcomes = probeEndpoints(parsed, endpoints, 750, 32, nil)
	} else {
		outcomes = probeEndpoints(parsed, endpoints, 750, 32, nil)
		if !anyOutcomeOK(outcomes) {
			awgRaw := withAmneziaObfuscation(base.Raw)
			if awgParsed, err := parseConfig(awgRaw); err == nil {
				awgOutcomes := probeEndpoints(awgParsed, endpoints, 750, 32, nil)
				if anyOutcomeOK(awgOutcomes) {
					outcomes = awgOutcomes
					activeRaw = awgRaw
					method = "AmneziaWG-handshake"
				} else {
					outcomes = append(outcomes, awgOutcomes...)
				}
			}
		}
	}

	var working []Outcome
	var failed []Outcome
	for _, o := range outcomes {
		if o.OK {
			working = append(working, o)
		} else if len(failed) < 3 && o.Error != "таймаут" {
			failed = append(failed, o)
		}
	}
	sort.Slice(working, func(i, j int) bool { return working[i].RTTMs < working[j].RTTMs })
	if len(working) == 0 {
		var errs []string
		seenErr := map[string]bool{}
		for _, o := range outcomes {
			if o.Error != "" && !seenErr[o.Error] {
				seenErr[o.Error] = true
				errs = append(errs, o.Error)
			}
			if len(errs) >= 4 {
				break
			}
		}
		for i, o := range failed {
			if i >= 3 {
				break
			}
			res.Candidates = append(res.Candidates, OptimizeCandidate{
				Endpoint: o.Endpoint(), Host: o.Host, Port: o.Port, OK: false, Error: o.Error,
			})
		}
		detail := ""
		if len(errs) > 0 {
			detail = " (" + strings.Join(errs, ", ") + ")"
		}
		res.Message = fmt.Sprintf("Рабочих UDP-эндпоинтов WARP не найдено: проверено %d%s. Попробуйте другую сеть или Wi-Fi/мобильный интернет.", len(endpoints), detail)
		return res
	}

	best := working[0]
	lowPing := make([]Outcome, 0, 4)
	for _, o := range working {
		if o.RTTMs-best.RTTMs <= lowPingBandMs && len(lowPing) < 4 {
			lowPing = append(lowPing, o)
		}
	}
	for i, o := range lowPing {
		res.Candidates = append(res.Candidates, OptimizeCandidate{
			Endpoint: o.Endpoint(), Host: o.Host, Port: o.Port, OK: true, RTTMs: o.RTTMs, Selected: i == 0,
		})
	}
	bestEndpoint := best.Endpoint()
	raw := withKeepalive(withEndpoint(activeRaw, bestEndpoint), 10)
	if _, err := parseConfig(raw); err != nil {
		res.Message = "Не удалось собрать оптимизированный конфиг: " + formatError(err)
		return res
	}
	kind := configKind(raw)
	if kind == "AmneziaWG" && base.Kind == "WARP" {
		// Keep display kind consistent with where the config came from.
		kind = "WARP"
	}
	res.Chosen = &StoredConfig{
		ID:        randomHex(16),
		Name:      baseRoot + " · " + bestEndpoint,
		Raw:       raw,
		Source:    "auto",
		CreatedAt: time.Now().UnixMilli(),
		Endpoint:  bestEndpoint,
		Kind:      kind,
	}
	res.ChosenEndpoint = bestEndpoint
	res.Message = fmt.Sprintf("Выбран %s: %.1f мс (%s, проверено %d адресов, рабочих %d).", bestEndpoint, best.RTTMs, method, len(endpoints), len(working))
	return res
}

func anyOutcomeOK(list []Outcome) bool {
	for _, o := range list {
		if o.OK {
			return true
		}
	}
	return false
}

func valueOrZero(v *float64) float64 {
	if v == nil {
		return 0
	}
	return *v
}

func nonEmpty(s, def string) string {
	if strings.TrimSpace(s) == "" {
		return def
	}
	return s
}
