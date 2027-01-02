package engine

import (
	"context"
	"testing"

	"netmerge-android/internal/nics"
)

func TestExcludedByLinkKind(t *testing.T) {
	cell := nic("Mobile data", "10.0.0.2", 1)
	cell.Phone = true
	s := NewScheduler([]nics.Nic{nic("Wi-Fi", "10.0.0.1", 1), cell})
	for links, want := range map[int]string{LinkWifi: "Wi-Fi", LinkMobile: "Mobile data"} {
		ctx := WithLinks(context.Background(), links)
		for range 20 {
			sl := s.AcquireDest(Fam4, s.excluded(linksFrom(ctx)), "app:1")
			if sl == nil || sl.Name != want {
				t.Fatalf("links %d picked %v, want %s", links, sl, want)
			}
		}
	}
	if n := len(s.excluded(LinkAny)); n != 0 {
		t.Fatalf("LinkAny excluded %d links", n)
	}
}
