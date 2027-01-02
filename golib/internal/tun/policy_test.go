package tun

import (
	"testing"

	"netmerge-android/internal/engine"
)

func TestAppRules(t *testing.T) {
	defer SetAppRules("{}")
	if err := SetAppRules(`{"10001":0,"10002":1,"10003":2}`); err != nil {
		t.Fatal(err)
	}
	for uid, want := range map[int]int{10001: 0, 10002: engine.LinkWifi, 10003: engine.LinkMobile, 10004: engine.LinkAny, -1: engine.LinkAny} {
		if got := allowedLinks(uid); got != want {
			t.Errorf("allowedLinks(%d) = %d, want %d", uid, got, want)
		}
	}
	if SetAppRules("nonsense") == nil {
		t.Error("bad JSON accepted")
	}
}
