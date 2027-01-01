package main

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"os"
	"path/filepath"
	"sync"
	"time"
)

// Config is stored as JSON at /etc/callmeow/config.json.
type Config struct {
	Listen            string  `json:"listen"`              // e.g. ":8443"
	Domain            string  `json:"domain"`              // e.g. "call.example.com" (empty = use IP)
	PublicIP          string  `json:"public_ip"`           // detected at install
	CertFile          string  `json:"cert_file"`           // TLS cert (empty = plain HTTP)
	KeyFile           string  `json:"key_file"`            // TLS key
	PanelPath         string  `json:"panel_path"`          // secret panel path, e.g. "/panel-ab12cd"
	AdminUser         string  `json:"admin_user"`          //
	AdminPassHash     string  `json:"admin_pass_hash"`     // bcrypt
	TurnSecret        string  `json:"turn_secret"`         // shared with coturn (use-auth-secret)
	TurnPort          int     `json:"turn_port"`           // 3478
	TurnTLSPort       int     `json:"turn_tls_port"`       // 5349 (0 = off)
	RelayOnly         bool    `json:"relay_only"`          // force all media through our TURN server
	MaxVideoKbps      int     `json:"max_video_kbps"`      // quality ceiling sent to clients
	ConfigRev         int     `json:"config_rev"`          // one-time migrations of old defaults
	SMSEnabled        bool    `json:"sms_enabled"`         // phone verification by SMS (off by default)
	SMSProviderURL    string  `json:"sms_provider_url"`    // generic HTTP gateway, {phone} and {code} placeholders
	AutoBlockRejects  int     `json:"auto_block_rejects"`  // auto-block sender after N rejected requests (0 = off)
	RegistrationOpen  bool    `json:"registration_open"`   // allow new sign-ups
	DataDir           string  `json:"data_dir"`            // /var/lib/callmeow
	DefaultCC         string  `json:"default_cc"`          // country code for numbers typed with a leading 0, e.g. "98"
	MaxFileMB         int     `json:"max_file_mb"`         // largest photo/file one message may carry (MiB), default 100
	WeeklyQuotaMB     int     `json:"weekly_quota_mb"`     // upload quota per user per ISO week (MiB), default 200 (0.9.0; was weekly_quota_gb)
	FileRetentionDays int     `json:"file_retention_days"` // uploaded files are deleted after this many days, default 60
	SavedQuotaMB      int     `json:"saved_quota_mb"`      // Saved Messages space per user (0.8.0), default 200
	MaxRoomSize       int     `json:"max_room_size"`       // people in one group call (0.7.0), default 8, at most 16
	SFUPort           int     `json:"sfu_port"`            // UDP port for group-call media, 0 = the app's port number
	Relays            []Relay `json:"relays"`              // servers abroad that pass users through to this one (0.6.0)
	WebApp            bool    `json:"web_app"`             // serve the browser app at /app/ (0.9.0), default on
}

const (
	defaultMaxFileMB         = 100
	defaultWeeklyQuotaMB     = 200
	defaultFileRetentionDays = 60
)

// maxFileBytes, weeklyQuotaBytes and retention fall back to the defaults when unset or invalid.
func (c Config) maxFileBytes() int64 {
	if c.MaxFileMB <= 0 {
		return defaultMaxFileMB << 20
	}
	return int64(c.MaxFileMB) << 20
}

func (c Config) savedQuotaBytes() int64 {
	if c.SavedQuotaMB <= 0 {
		return 200 << 20
	}
	return int64(c.SavedQuotaMB) << 20
}

func (c Config) weeklyQuotaBytes() int64 {
	if c.WeeklyQuotaMB <= 0 {
		return defaultWeeklyQuotaMB << 20
	}
	return int64(c.WeeklyQuotaMB) << 20
}

func (c Config) retention() time.Duration {
	d := c.FileRetentionDays
	if d <= 0 {
		d = defaultFileRetentionDays
	}
	return time.Duration(d) * 24 * time.Hour
}

var (
	cfgMu   sync.RWMutex
	cfg     *Config
	cfgPath = "/etc/callmeow/config.json"
)

func randHex(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func defaultConfig() *Config {
	return &Config{
		Listen:            ":8443",
		PanelPath:         "/panel-" + randHex(4),
		AdminUser:         "admin",
		TurnSecret:        randHex(24),
		TurnPort:          3478,
		TurnTLSPort:       5349,
		RelayOnly:         true,
		MaxVideoKbps:      1200,
		ConfigRev:         1,
		AutoBlockRejects:  3,
		RegistrationOpen:  true,
		DataDir:           "/var/lib/callmeow",
		DefaultCC:         "98",
		MaxFileMB:         defaultMaxFileMB,
		WeeklyQuotaMB:     defaultWeeklyQuotaMB,
		FileRetentionDays: defaultFileRetentionDays,
		WebApp:            true,
	}
}

func loadConfig() (*Config, error) {
	b, err := os.ReadFile(cfgPath)
	if err != nil {
		if os.IsNotExist(err) {
			c := defaultConfig()
			return c, saveConfig(c)
		}
		return nil, err
	}
	c := defaultConfig()
	c.ConfigRev = 0
	if err := json.Unmarshal(b, c); err != nil {
		return nil, err
	}
	if c.ConfigRev < 1 {
		// 0.2.3: 2500 kbps video caused queueing delay on typical mobile links; 1200 keeps 540p smooth
		if c.MaxVideoKbps == 2500 {
			c.MaxVideoKbps = 1200
		}
		c.ConfigRev = 1
		_ = saveConfig(c)
	}
	if migrateQuotaMB(c, b) {
		_ = saveConfig(c)
	}
	return c, nil
}

// migrateQuotaMB moves the old weekly_quota_gb setting to weekly_quota_mb (0.9.0). The quota was
// meant in megabytes: the old default of 200 (GB) becomes the new default of 200 MB; any other
// value someone chose on purpose keeps its size (N GB = N*1024 MB). Returns true when the file
// still had the old key and must be saved without it.
func migrateQuotaMB(c *Config, raw []byte) bool {
	var keys map[string]json.RawMessage
	if json.Unmarshal(raw, &keys) != nil {
		return false
	}
	old, hasOld := keys["weekly_quota_gb"]
	if !hasOld {
		return false
	}
	if _, hasNew := keys["weekly_quota_mb"]; !hasNew {
		var gb int
		_ = json.Unmarshal(old, &gb)
		c.WeeklyQuotaMB = quotaGBToMB(gb)
	}
	return true
}

// quotaGBToMB converts an old weekly_quota_gb value: 200 (the old default) and unset values
// become the 200 MB default, anything else N GB becomes N*1024 MB.
func quotaGBToMB(gb int) int {
	if gb <= 0 || gb == 200 {
		return defaultWeeklyQuotaMB
	}
	return gb * 1024
}

func saveConfig(c *Config) error {
	if err := os.MkdirAll(filepath.Dir(cfgPath), 0o700); err != nil {
		return err
	}
	b, _ := json.MarshalIndent(c, "", "  ")
	tmp := cfgPath + ".tmp"
	if err := os.WriteFile(tmp, b, 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, cfgPath)
}

func getCfg() Config {
	cfgMu.RLock()
	defer cfgMu.RUnlock()
	return *cfg
}

func updateCfg(fn func(c *Config)) error {
	cfgMu.Lock()
	defer cfgMu.Unlock()
	fn(cfg)
	return saveConfig(cfg)
}
