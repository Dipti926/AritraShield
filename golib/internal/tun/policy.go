package tun

import (
	"encoding/json"
	"errors"
	"strconv"
	"sync/atomic"

	"netmerge-android/internal/engine"
)

var (
	errBlocked = errors.New("blocked by the firewall")
	errRefused = errors.New("refused: DNS-over-TLS to the tunnel resolver")
)

// The resolvers the VPN hands to Android (see AritraShieldVpnService).
var tunnelResolvers = map[string]bool{"1.1.1.1": true, "8.8.8.8": true, "2606:4700:4700::1111": true}

// app uid -> the kinds of link it may use; an app that is not listed may use all of them.
var appRules atomic.Pointer[map[int]int]

// SetAppRules replaces the per-app rules with a JSON object such as {"10123":0,"10200":1}, where
// the value is a mask of engine.LinkWifi and engine.LinkMobile and 0 blocks the app.
func SetAppRules(js string) error {
	var in map[string]int
	if err := json.Unmarshal([]byte(js), &in); err != nil {
		return err
	}
	rules := make(map[int]int, len(in))
	for k, v := range in {
		uid, err := strconv.Atoi(k)
		if err != nil {
			return err
		}
		rules[uid] = v & engine.LinkAny
	}
	appRules.Store(&rules)
	return nil
}

func hasRules() bool {
	r := appRules.Load()
	return r != nil && len(*r) > 0
}

// allowedLinks is the mask for uid. A flow whose owner is unknown is allowed.
func allowedLinks(uid int) int {
	if r := appRules.Load(); r != nil && uid >= 0 {
		if v, ok := (*r)[uid]; ok {
			return v
		}
	}
	return engine.LinkAny
}
