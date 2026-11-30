package main

import (
	"crypto/rand"
	"fmt"
	"math/big"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

// SMS verification is built in but OFF by default (config.sms_enabled=false).
// The gateway is any HTTP GET URL with {phone} and {code} placeholders, e.g.
//   https://api.example-sms.com/send?key=XXX&to={phone}&text=CallMeow+code:+{code}

type smsCode struct {
	code    string
	expires time.Time
	tries   int
}

var (
	smsMu    sync.Mutex
	smsCodes = map[string]*smsCode{}
)

func sendSMSCode(phone string) error {
	if !validPhone(phone) {
		return fmt.Errorf("invalid phone")
	}
	n, _ := rand.Int(rand.Reader, big.NewInt(900000))
	code := fmt.Sprintf("%06d", n.Int64()+100000)
	smsMu.Lock()
	if c, ok := smsCodes[phone]; ok && time.Until(c.expires) > 4*time.Minute {
		smsMu.Unlock()
		return nil // throttle: one code per minute
	}
	smsCodes[phone] = &smsCode{code: code, expires: time.Now().Add(5 * time.Minute)}
	smsMu.Unlock()
	tpl := getCfg().SMSProviderURL
	if tpl == "" {
		return fmt.Errorf("no sms provider configured")
	}
	u := strings.NewReplacer("{phone}", url.QueryEscape(phone), "{code}", code).Replace(tpl)
	cl := &http.Client{Timeout: 10 * time.Second}
	resp, err := cl.Get(u)
	if err != nil {
		return err
	}
	resp.Body.Close()
	if resp.StatusCode >= 300 {
		return fmt.Errorf("gateway status %d", resp.StatusCode)
	}
	return nil
}

func checkSMSCode(phone, code string) bool {
	smsMu.Lock()
	defer smsMu.Unlock()
	c, ok := smsCodes[phone]
	if !ok || time.Now().After(c.expires) {
		return false
	}
	c.tries++
	if c.tries > 5 {
		delete(smsCodes, phone)
		return false
	}
	if c.code == code {
		delete(smsCodes, phone)
		return true
	}
	return false
}
