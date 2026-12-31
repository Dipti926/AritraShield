package engine

import (
	"testing"
	"time"

	"netmerge-android/internal/nics"
)

func wifiAndPhone(wifiMbit, phoneMbit float64) (s *Scheduler, wifi, phone *Slot) {
	p := nic("Mobile data", "10.1.0.2", 1)
	p.Phone = true
	s = NewScheduler([]nics.Nic{nic("Wi-Fi", "10.0.0.1", 1), p})
	wifi, phone = s.slots[0], s.slots[1]
	wifi.peak[Fam4], phone.peak[Fam4] = wifiMbit*bytesPerMbit, phoneMbit*bytesPerMbit
	return s, wifi, phone
}

func lone(s *Scheduler, f Family, n int) []*Slot {
	out := make([]*Slot, n)
	for i := range out {
		out[i] = s.AcquireFor(f, nil)
		s.ReleaseFor(out[i], f)
	}
	return out
}

func runTicks(s *Scheduler, sl *Slot, mbit float64, d time.Duration) {
	for range int(d / time.Second) {
		sl.bytesIn[Fam4].Add(int64(mbit * bytesPerMbit))
		s.Tick(time.Second)
	}
}

func TestPhoneKeepAliveIsTwoMinutes(t *testing.T) {
	s, wifi, phone := wifiAndPhone(0, 0)
	if got := s.keepAlive(wifi); got != 30*time.Second {
		t.Fatalf("Wi-Fi keep-alive %s, want 30s", got)
	}
	if got := s.keepAlive(phone); got != 2*time.Minute {
		t.Fatalf("Cellular keep-alive %s, want 2m", got)
	}
}

func TestStandbyOnlyWhenItCostsNoSpeed(t *testing.T) {
	for _, c := range []struct {
		name           string
		wifi, phone    float64
		phoneGetsAFlow bool
	}{
		{"slower phone stays off", 100, 50, false},
		{"equal phone stays off", 50, 50, false},
		{"faster 5G phone gets flows", 10, 300, true},
		{"unmeasured phone gets flows", 100, 0, true},
		{"unmeasured wifi gets flows", 0, 50, true},
	} {
		t.Run(c.name, func(t *testing.T) {
			s, _, _ := wifiAndPhone(c.wifi, c.phone)
			got := countBy(lone(s, Fam4, 40), "Mobile data")
			if c.phoneGetsAFlow && got == 0 {
				t.Fatal("phone got 0 of 40 lone flows when it should be usable")
			}
			if !c.phoneGetsAFlow && got != 0 {
				t.Fatalf("phone got %d of 40 lone flows while Wi-Fi was idle and at least as fast", got)
			}
		})
	}
}

func TestStandbySpillsOverWhenWifiIsBusy(t *testing.T) {
	s, wifi, _ := wifiAndPhone(50, 50)
	// >= standbyFlows concurrent flows bring cellular in immediately.
	p := acquireN(s, 8)
	if w, ph := countBy(p, "Wi-Fi"), countBy(p, "Mobile data"); w != 4 || ph != 4 {
		t.Fatalf("want 4/4 with 8 concurrent flows, got Wi-Fi=%d Mobile=%d", w, ph)
	}
	for i, sl := range p[:standbyFlows] {
		if sl.Name != "Wi-Fi" {
			t.Fatalf("flow %d woke cellular before Wi-Fi hit standbyFlows", i)
		}
	}

	// Rate-based trigger catches UDP/QUIC streams that hold no TCP slot.
	s2, wifi2, _ := wifiAndPhone(50, 50)
	_ = wifi
	wifi2.rateIn[Fam4] = standbyRate
	p2 := acquireN(s2, 2)
	if countBy(p2, "Mobile data") != 1 {
		t.Fatalf("expected cellular spillover when Wi-Fi rate >= standbyRate, got %d", countBy(p2, "Mobile data"))
	}
}

func TestStandbyFallsBackWhenWifiDownOrExcluded(t *testing.T) {
	s, wifi, phone := wifiAndPhone(100, 50)
	if got := s.Acquire(map[string]struct{}{"Wi-Fi": {}}); got != phone {
		t.Fatal("retry excluding Wi-Fi must fall back to cellular")
	}
	s.Release(phone)
	s.SetState(phone, Fam4, true)
	s.SetState(wifi, Fam4, false)
	if got := s.Acquire(nil); got != phone {
		t.Fatal("with Wi-Fi down cellular must carry the flow")
	}
}

func TestIdlePhoneProbedRarelyAndSkippedWhileDataArrives(t *testing.T) {
	s, wifi, phone := wifiAndPhone(0, 0)
	clock := time.Unix(1000, 0)
	s.now = func() time.Time { return clock }
	due := func() map[*Slot]bool {
		got := map[*Slot]bool{}
		for _, j := range s.probeDue() {
			got[j.sl] = true
			j.sl.probing[j.f].Store(false)
		}
		return got
	}
	if got := due(); !got[wifi] || !got[phone] {
		t.Fatal("new links should be probed once immediately")
	}
	s.SetState(wifi, Fam4, true)
	s.SetState(phone, Fam4, true)

	// After 15s neither healthy link is probed on Android (Wi-Fi 60s, phone 2m).
	clock = clock.Add(probeEveryUp)
	if got := due(); got[wifi] || got[phone] {
		t.Fatalf("healthy links should stay quiet at 15s: wifi=%v phone=%v", got[wifi], got[phone])
	}
	// At 60s Wi-Fi is due (silent), phone still sleeps until 2m.
	clock = clock.Add(probeEveryUpWifi - probeEveryUp)
	if got := due(); !got[wifi] || got[phone] {
		t.Fatalf("at 60s want wifi=true phone=false, got wifi=%v phone=%v", got[wifi], got[phone])
	}
	// At 2m phone is due when completely silent.
	clock = clock.Add(probeEveryPhone - probeEveryUpWifi)
	if !due()[phone] {
		t.Fatal("silent phone should be probed at 2m")
	}

	// Active inbound traffic skips the probe completely (heard[f]).
	clock = clock.Add(probeEveryPhone)
	phone.bytesIn[Fam4].Add(1000)
	s.Tick(time.Second)
	if due()[phone] {
		t.Fatal("phone carrying live traffic must NOT be probed")
	}
	// Once traffic stops past probeEveryUp, the deferred probe fires.
	clock = clock.Add(probeEveryUp + time.Second)
	if !due()[phone] {
		t.Fatal("once traffic stops, deferred probe should fire")
	}
}

func TestSuspectExponentialBackoff(t *testing.T) {
	s, _, phone := wifiAndPhone(0, 0)
	clock := time.Unix(2000, 0)
	s.now = func() time.Time { return clock }
	due := func() bool {
		jobs := s.probeDue()
		for _, j := range jobs {
			j.sl.probing[j.f].Store(false)
		}
		for _, j := range jobs {
			if j.sl == phone && j.f == Fam4 {
				return true
			}
		}
		return false
	}

	s.SetState(phone, Fam4, true)
	phone.lastProbe[Fam4] = clock

	// First timeout after 15s triggers suspect probe.
	clock = clock.Add(probeEveryUp)
	s.Suspect(phone, Fam4)
	if !due() {
		t.Fatal("first suspect timeout at 15s should trigger a probe")
	}
	// Passing probe doubles suspectWait -> 30s.
	s.SetState(phone, Fam4, true)

	// Another timeout 15s later must NOT wake the radio.
	clock = clock.Add(probeEveryUp)
	s.Suspect(phone, Fam4)
	if due() {
		t.Fatal("second suspect at 15s must be suppressed by 30s backoff")
	}
	// At 30s it is allowed again.
	clock = clock.Add(probeEveryUp)
	s.Suspect(phone, Fam4)
	if !due() {
		t.Fatal("suspect at 30s should be allowed")
	}
	// Passing again doubles suspectWait -> 60s.
	s.SetState(phone, Fam4, true)
	clock = clock.Add(30 * time.Second)
	s.Suspect(phone, Fam4)
	if due() {
		t.Fatal("third suspect at 30s must be suppressed by 60s backoff")
	}
	// At 60s it is allowed again, and a failure resets suspectWait back to 0.
	clock = clock.Add(30 * time.Second)
	s.Suspect(phone, Fam4)
	if !due() {
		t.Fatal("third suspect at 60s should be allowed")
	}
	s.SetState(phone, Fam4, false)
	if phone.suspectWait[Fam4] != 0 {
		t.Fatalf("failed suspect probe must reset suspectWait to 0, got %s", phone.suspectWait[Fam4])
	}
}

func TestPhoneCoolingOptIn(t *testing.T) {
	s, _, phone := wifiAndPhone(0, 0)
	if s.PhoneCooling() {
		t.Fatal("cooling must be off by default")
	}
	runTicks(s, phone, 100, coolBurst)
	if phone.limitMbps() != 0 {
		t.Fatal("phone must not be throttled when cooling is off")
	}

	s.SetPhoneCooling(true)
	runTicks(s, phone, 100, coolBurst)
	if got := phone.limitMbps(); got != DefaultCoolMbps {
		t.Fatalf("after coolBurst limit = %v, want %v", got, float64(DefaultCoolMbps))
	}
	runTicks(s, phone, 0, coolBurst*coolRest/2)
	if phone.limitMbps() != 0 {
		t.Fatal("rested phone must have its cooling cap removed")
	}
}

func TestUpdateTracksPhoneFlag(t *testing.T) {
	s, _, phone := wifiAndPhone(0, 0)
	if !phone.phone.Load() {
		t.Fatal("setup: expected phone=true")
	}
	s.Update([]nics.Nic{nic("Wi-Fi", "10.0.0.1", 1), nic("Mobile data", "10.1.0.2", 1)})
	if phone.phone.Load() {
		t.Fatal("Update must clear Phone flag when adapter is no longer marked as cellular")
	}
}

func TestHasActiveTraffic(t *testing.T) {
	s, wifi, _ := wifiAndPhone(0, 0)
	if s.HasActiveTraffic() {
		t.Fatal("fresh idle scheduler must report no active traffic")
	}
	wifi.bytesIn[Fam4].Add(1024)
	s.Tick(time.Second)
	if !s.HasActiveTraffic() {
		t.Fatal("scheduler with recent bytes must report active traffic")
	}
	s.Tick(time.Second)
	if s.HasActiveTraffic() {
		t.Fatal("scheduler with no new bytes or open flows must return to idle")
	}
}
