package main

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

type StoredConfig struct {
	ID        string `json:"id"`
	Name      string `json:"name"`
	Raw       string `json:"raw"`
	Source    string `json:"source"`
	CreatedAt int64  `json:"createdAt"`
	Endpoint  string `json:"endpoint"`
	Kind      string `json:"kind"`
}

type GameProfile struct {
	ID      string   `json:"id"`
	Name    string   `json:"name"`
	Targets []string `json:"targets"`
}

type storedData struct {
	Configs           []StoredConfig `json:"configs"`
	SelectedConfigID  string         `json:"selectedConfigId"`
	Profiles          []GameProfile  `json:"profiles"`
	SelectedProfileID string         `json:"selectedProfileId"`
}

type Store struct {
	mu   sync.Mutex
	dir  string
	file string
	key  []byte
	data storedData
}

func randomHex(n int) string {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		panic(err)
	}
	return hex.EncodeToString(b)
}

func defaultProfiles() []GameProfile {
	return []GameProfile{
		{ID: "freefire", Name: "Free Fire", Targets: []string{"ff.garena.com:443", "ff.garena.com:9339", "1.1.1.1:443", "8.8.8.8:443"}},
		{ID: "pubgm", Name: "PUBG Mobile", Targets: []string{"www.pubgmobile.com:443", "1.1.1.1:443"}},
		{ID: "bgmi", Name: "BGMI", Targets: []string{"www.battlegroundsmobileindia.com:443", "1.1.1.1:443"}},
		{ID: "mlbb", Name: "Mobile Legends", Targets: []string{"www.mobilelegends.com:443", "1.1.1.1:443"}},
		{ID: "standoff", Name: "Standoff 2", Targets: []string{"standoff2.com:443", "1.1.1.1:443"}},
		{ID: "codm", Name: "Call of Duty: Mobile", Targets: []string{"www.callofduty.com:443", "1.1.1.1:443"}},
		{ID: "roblox", Name: "Roblox", Targets: []string{"www.roblox.com:443", "gamejoin.roblox.com:443", "auth.roblox.com:443", "1.1.1.1:443"}},
		{ID: "brawlstars", Name: "Brawl Stars", Targets: []string{"game.brawlstarsgame.com:9339", "id.supercell.com:443", "www.brawlstars.com:443", "1.1.1.1:443"}},
		{ID: "clashofclans", Name: "Clash of Clans", Targets: []string{"game.clashofclans.com:9339", "gamea.clashofclans.com:9339", "id.supercell.com:443", "www.clashofclans.com:443", "1.1.1.1:443"}},
		{ID: "clashroyale", Name: "Clash Royale", Targets: []string{"game.clashroyaleapp.com:9339", "id.supercell.com:443", "clashroyale.com:443", "1.1.1.1:443"}},
		{ID: "squadbusters", Name: "Squad Busters", Targets: []string{"game.squadbustersgame.com:9339", "id.supercell.com:443", "squadbustersgame.com:443", "1.1.1.1:443"}},
		{ID: "hayday", Name: "Hay Day", Targets: []string{"game.haydaygame.com:9339", "id.supercell.com:443", "haydaygame.com:443", "1.1.1.1:443"}},
		{ID: "boombeach", Name: "Boom Beach", Targets: []string{"game.boombeachgame.com:9339", "id.supercell.com:443", "boombeachgame.com:443", "1.1.1.1:443"}},
		{ID: "supercellid", Name: "Supercell ID", Targets: []string{"id.supercell.com:443", "1.1.1.1:443"}},
		{ID: "genshin", Name: "Genshin Impact", Targets: []string{"genshin.hoyoverse.com:443", "1.1.1.1:443"}},
		{ID: "fortnite", Name: "Fortnite", Targets: []string{"www.epicgames.com:443", "1.1.1.1:443"}},
		{ID: "wildrift", Name: "Wild Rift", Targets: []string{"wildrift.leagueoflegends.com:443", "1.1.1.1:443"}},
		{ID: "arenaofvalor", Name: "Arena of Valor", Targets: []string{"www.arenaofvalor.com:443", "1.1.1.1:443"}},
		{ID: "amongus", Name: "Among Us", Targets: []string{"innersloth.com:443", "1.1.1.1:443"}},
		{ID: "universal", Name: "Универсальный", Targets: []string{"1.1.1.1:443", "8.8.8.8:443"}},
	}
}

// legacyDefaultTargets — старые встроенные цели, которые заменяются новыми
// игровыми доменами Supercell (порт 9339) и id.supercell.com.
var legacyDefaultTargets = map[string][]string{
	"freefire":     {"ff.garena.com:443", "1.1.1.1:443", "8.8.8.8:443"},
	"pubgm":        {"www.pubgmobile.com:443", "1.1.1.1:443"},
	"bgmi":         {"www.battlegroundsmobileindia.com:443", "1.1.1.1:443"},
	"mlbb":         {"www.mobilelegends.com:443", "1.1.1.1:443"},
	"standoff":     {"standoff2.com:443", "1.1.1.1:443"},
	"codm":         {"www.callofduty.com:443", "1.1.1.1:443"},
	"roblox":       {"www.roblox.com:443", "1.1.1.1:443"},
	"brawlstars":   {"www.brawlstars.com:443", "1.1.1.1:443"},
	"clashofclans": {"www.clashofclans.com:443", "1.1.1.1:443"},
	"clashroyale":  {"clashroyale.com:443", "1.1.1.1:443"},
	"genshin":      {"genshin.hoyoverse.com:443", "1.1.1.1:443"},
	"fortnite":     {"www.epicgames.com:443", "1.1.1.1:443"},
	"wildrift":     {"wildrift.leagueoflegends.com:443", "1.1.1.1:443"},
	"arenaofvalor": {"www.arenaofvalor.com:443", "1.1.1.1:443"},
	"amongus":      {"innersloth.com:443", "1.1.1.1:443"},
	"universal":    {"1.1.1.1:443", "8.8.8.8:443"},
}

func sameTargets(a, b []string) bool {
	if len(a) != len(b) {
		return false
	}
	for i := range a {
		if a[i] != b[i] {
			return false
		}
	}
	return true
}

func isSupercellProfile(id string) bool {
	switch id {
	case "clashofclans", "clashroyale", "brawlstars", "squadbusters", "hayday", "boombeach", "supercellid":
		return true
	}
	return false
}

func defaultProfileIDs() map[string]bool {
	m := map[string]bool{}
	for _, p := range defaultProfiles() {
		m[p.ID] = true
	}
	return m
}

func mergeProfiles(stored, defaults []GameProfile) []GameProfile {
	defaultsByID := map[string]GameProfile{}
	for _, d := range defaults {
		defaultsByID[d.ID] = d
	}
	seen := map[string]bool{}
	var out []GameProfile
	for _, p := range stored {
		if p.ID == "" || len(p.Targets) == 0 || seen[p.ID] {
			continue
		}
		if legacy, ok := legacyDefaultTargets[p.ID]; ok && sameTargets(p.Targets, legacy) {
			if d, ok := defaultsByID[p.ID]; ok {
				p = d
			}
		}
		seen[p.ID] = true
		out = append(out, p)
	}
	for _, d := range defaults {
		if !seen[d.ID] {
			out = append(out, d)
			seen[d.ID] = true
		}
	}
	if len(out) == 0 {
		return defaults
	}
	return out
}

func writeAtomic(path string, data []byte, mode os.FileMode) error {
	dir := filepath.Dir(path)
	tmp, err := os.CreateTemp(dir, ".tmp-*")
	if err != nil {
		return err
	}
	tmpName := tmp.Name()
	defer os.Remove(tmpName)
	if err := tmp.Chmod(mode); err != nil {
		tmp.Close()
		return err
	}
	if _, err := tmp.Write(data); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Sync(); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	return os.Rename(tmpName, path)
}

func NewStore(dir string) (*Store, error) {
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, fmt.Errorf("не удалось создать папку данных: %w", err)
	}
	_ = os.Chmod(dir, 0o700)
	keyPath := filepath.Join(dir, "store.key")
	var key []byte
	if b, err := os.ReadFile(keyPath); err == nil {
		if len(b) != 32 {
			return nil, errors.New("повреждён ключ локального хранилища")
		}
		key = b
		_ = os.Chmod(keyPath, 0o600)
	} else if os.IsNotExist(err) {
		key = cryptoRandBytes(32)
		if err := writeAtomic(keyPath, key, 0o600); err != nil {
			return nil, fmt.Errorf("не удалось сохранить ключ хранилища: %w", err)
		}
	} else {
		return nil, err
	}
	s := &Store{
		dir:  dir,
		file: filepath.Join(dir, "store.enc"),
		key:  key,
	}
	s.data = storedData{Configs: []StoredConfig{}, Profiles: defaultProfiles(), SelectedProfileID: "freefire"}
	if b, err := os.ReadFile(s.file); err == nil && len(b) > 0 {
		plain, err := aesGCMOpen(key, b)
		if err != nil {
			return nil, errors.New("не удалось расшифровать локальное хранилище (повреждён файл или ключ)")
		}
		var d storedData
		if err := json.Unmarshal(plain, &d); err != nil {
			return nil, errors.New("повреждён формат локального хранилища")
		}
		if d.Configs == nil {
			d.Configs = []StoredConfig{}
		}
		d.Profiles = mergeProfiles(d.Profiles, defaultProfiles())
		s.data = d
	} else if err != nil && !os.IsNotExist(err) {
		return nil, err
	}
	s.normalizeLocked()
	_ = s.saveLocked()
	return s, nil
}

func (s *Store) normalizeLocked() {
	if len(s.data.Profiles) == 0 {
		s.data.Profiles = defaultProfiles()
	}
	profileOK := false
	for _, p := range s.data.Profiles {
		if p.ID == s.data.SelectedProfileID {
			profileOK = true
			break
		}
	}
	if !profileOK {
		s.data.SelectedProfileID = s.data.Profiles[0].ID
	}
	configOK := false
	for _, c := range s.data.Configs {
		if c.ID == s.data.SelectedConfigID {
			configOK = true
			break
		}
	}
	if !configOK {
		if len(s.data.Configs) > 0 {
			s.data.SelectedConfigID = s.data.Configs[0].ID
		} else {
			s.data.SelectedConfigID = ""
		}
	}
}

func (s *Store) saveLocked() error {
	plain, err := json.Marshal(s.data)
	if err != nil {
		return err
	}
	sealed, err := aesGCMSeal(s.key, plain)
	if err != nil {
		return err
	}
	return writeAtomic(s.file, sealed, 0o600)
}

func cloneConfig(c StoredConfig) StoredConfig { return c }

func cloneProfiles(in []GameProfile) []GameProfile {
	out := make([]GameProfile, len(in))
	for i, p := range in {
		targets := append([]string{}, p.Targets...)
		out[i] = GameProfile{ID: p.ID, Name: p.Name, Targets: targets}
	}
	return out
}

func (s *Store) Configs() []StoredConfig {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := make([]StoredConfig, len(s.data.Configs))
	copy(out, s.data.Configs)
	return out
}

func (s *Store) SelectedConfigID() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.data.SelectedConfigID
}

func (s *Store) Config(id string) (StoredConfig, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, c := range s.data.Configs {
		if c.ID == id {
			return c, true
		}
	}
	return StoredConfig{}, false
}

func (s *Store) SelectedConfig() (StoredConfig, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, c := range s.data.Configs {
		if c.ID == s.data.SelectedConfigID {
			return c, true
		}
	}
	return StoredConfig{}, false
}

func (s *Store) AddConfig(c StoredConfig) (StoredConfig, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if c.ID == "" {
		c.ID = randomHex(16)
	}
	if c.CreatedAt == 0 {
		c.CreatedAt = time.Now().UnixMilli()
	}
	if strings.TrimSpace(c.Name) == "" {
		c.Name = "Конфиг"
	}
	if c.Kind == "" {
		c.Kind = configKind(c.Raw)
	}
	if c.Endpoint == "" {
		_, host, port := configEndpoint(c.Raw)
		if host != "" && port > 0 {
			c.Endpoint = endpointString(host, port)
		}
	}
	s.data.Configs = append(s.data.Configs, c)
	if s.data.SelectedConfigID == "" {
		s.data.SelectedConfigID = c.ID
	}
	if err := s.saveLocked(); err != nil {
		s.data.Configs = s.data.Configs[:len(s.data.Configs)-1]
		return StoredConfig{}, err
	}
	return c, nil
}

func (s *Store) DeleteConfig(id string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	idx := -1
	for i, c := range s.data.Configs {
		if c.ID == id {
			idx = i
			break
		}
	}
	if idx < 0 {
		return false
	}
	s.data.Configs = append(s.data.Configs[:idx], s.data.Configs[idx+1:]...)
	if s.data.SelectedConfigID == id {
		if len(s.data.Configs) > 0 {
			s.data.SelectedConfigID = s.data.Configs[0].ID
		} else {
			s.data.SelectedConfigID = ""
		}
	}
	_ = s.saveLocked()
	return true
}

func (s *Store) SelectConfig(id string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, c := range s.data.Configs {
		if c.ID == id {
			s.data.SelectedConfigID = id
			return s.saveLocked()
		}
	}
	return errors.New("конфиг не найден")
}

func (s *Store) Profiles() []GameProfile {
	s.mu.Lock()
	defer s.mu.Unlock()
	return cloneProfiles(s.data.Profiles)
}

func (s *Store) SelectedProfileID() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.data.SelectedProfileID
}

func (s *Store) SelectedProfile() GameProfile {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, p := range s.data.Profiles {
		if p.ID == s.data.SelectedProfileID {
			return GameProfile{ID: p.ID, Name: p.Name, Targets: append([]string{}, p.Targets...)}
		}
	}
	defs := defaultProfiles()
	return defs[0]
}

func (s *Store) SelectProfile(id string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, p := range s.data.Profiles {
		if p.ID == id {
			s.data.SelectedProfileID = id
			return s.saveLocked()
		}
	}
	return errors.New("профиль не найден")
}

func (s *Store) SaveProfile(id, name string, targets []string) (GameProfile, error) {
	var clean []string
	seen := map[string]bool{}
	for _, t := range targets {
		t = strings.TrimSpace(t)
		if t == "" {
			continue
		}
		if !validTarget(t) {
			return GameProfile{}, fmt.Errorf("некорректная цель: %s", t)
		}
		if !seen[t] {
			seen[t] = true
			clean = append(clean, t)
		}
	}
	if len(clean) == 0 {
		return GameProfile{}, errors.New("укажите хотя бы одну цель")
	}
	name = strings.TrimSpace(name)
	if name == "" {
		return GameProfile{}, errors.New("укажите название профиля")
	}
	if len(name) > 60 {
		name = name[:60]
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	id = strings.TrimSpace(id)
	if id == "" {
		id = "custom-" + randomHex(4)
	}
	for i, p := range s.data.Profiles {
		if p.ID == id {
			s.data.Profiles[i].Name = name
			s.data.Profiles[i].Targets = clean
			_ = s.saveLocked()
			return GameProfile{ID: id, Name: name, Targets: append([]string{}, clean...)}, nil
		}
	}
	p := GameProfile{ID: id, Name: name, Targets: clean}
	s.data.Profiles = append(s.data.Profiles, p)
	_ = s.saveLocked()
	return GameProfile{ID: p.ID, Name: p.Name, Targets: append([]string{}, clean...)}, nil
}

func (s *Store) DeleteProfile(id string) error {
	if defaultProfileIDs()[id] {
		return errors.New("встроенный профиль нельзя удалить")
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	idx := -1
	for i, p := range s.data.Profiles {
		if p.ID == id {
			idx = i
			break
		}
	}
	if idx < 0 {
		return errors.New("профиль не найден")
	}
	s.data.Profiles = append(s.data.Profiles[:idx], s.data.Profiles[idx+1:]...)
	if s.data.SelectedProfileID == id {
		s.data.SelectedProfileID = s.data.Profiles[0].ID
	}
	return s.saveLocked()
}
