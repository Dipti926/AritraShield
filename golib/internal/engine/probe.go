package engine

import (
	"net"
	"time"

	"netmerge-android/internal/nics"
)

// Internet reachability probes: a TCP connect to a well-known anycast IP, bound to the NIC.
var probeTargets = [2][]string{
	Fam4: {"1.1.1.1:443", "8.8.8.8:443"},
	Fam6: {"[2606:4700:4700::1111]:443", "[2001:4860:4860::8888]:443"},
}

const (
	probeTimeout           = 1500 * time.Millisecond
	probeEveryUp           = 15 * time.Second  // heard[f] freshness window and baseline for Suspect backoff
	probeEveryUpWifi       = 60 * time.Second  // gentle idle Wi-Fi check (OS ConnectivityManager tracks drops)
	probeEveryDown         = 30 * time.Second  // battery-gentle recovery interval when a link is down
	probeEveryDownPowerSav = 120 * time.Second // 2 minutes minimum for cellular/power-save recovery
)

func probe(sl *Slot, f Family) (bool, int64) {
	ip := sl.ip(f)
	if ip == nil {
		return false, 0
	}
	network := "tcp4"
	if f == Fam6 {
		network = "tcp6"
	}
	for _, t := range probeTargets[f] {
		d := net.Dialer{LocalAddr: &net.TCPAddr{IP: ip}, Control: nics.ForceEgress(sl.Index, f == Fam6), Timeout: probeTimeout}
		start := time.Now()
		if c, err := d.Dial(network, t); err == nil {
			rtt := time.Since(start).Milliseconds()
			if rtt < 1 {
				rtt = 1
			}
			c.Close()
			return true, rtt
		}
	}
	return false, 0
}

type probeJob struct {
	sl *Slot
	f  Family
}

// RunProbes uses net-merge's zero-waste passive-first health monitoring: cellular/phone links that
// are up are probed rarely (probeEveryPhone = 2m) and skipped entirely while data is arriving
// (heard[f]). Healthy Wi-Fi is checked only when silent. A timed-out flow wakes RunProbes via
// probeWake and is rate-limited by Suspect()'s exponential backoff.
func (s *Scheduler) RunProbes(stop <-chan struct{}) {
	t := time.NewTicker(30 * time.Second)
	defer t.Stop()
	runDue := func() {
		for _, j := range s.probeDue() {
			go func() {
				defer j.sl.probing[j.f].Store(false)
				up, rtt := probe(j.sl, j.f)
				s.SetStateWithRtt(j.sl, j.f, up, rtt)
			}()
		}
	}
	runDue()
	for {
		select {
		case <-stop:
			return
		case <-s.probeWake:
			runDue()
		case <-t.C:
			runDue()
		}
	}
}

// probeDue returns the (slot, family) pairs that need a connectivity check now and marks them in flight.
func (s *Scheduler) probeDue() []probeJob {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := s.now()
	ps := s.powerSave.Load()
	var due []probeJob
	for _, sl := range s.slots {
		if !sl.present {
			continue
		}
		for _, f := range []Family{Fam4, Fam6} {
			if sl.ip(f) == nil || sl.probing[f].Load() {
				continue
			}
			var every time.Duration
			switch sl.state[f] {
			case stateUnknown:
				every = 0
			case stateDown:
				every = probeEveryDown
				if ps || sl.phone.Load() {
					every = probeEveryDownPowerSav
				}
			case stateUp:
				// Upstream net-merge rule: skip probing a healthy link while traffic is arriving;
				// a timed-out flow (suspect) or deferred busy-failure (recheck) runs immediately
				// (already rate-limited by Suspect()'s exponential suspectWait backoff).
				if sl.suspect[f] || sl.recheck[f] {
					every = 0
				} else if sl.phone.Load() || ps {
					every = probeEveryPhone
				} else {
					every = probeEveryUpWifi
				}
			}
			if every > 0 && now.Sub(sl.lastProbe[f]) < every {
				continue
			}
			// Data arriving right now proves the link works without waking the radio.
			// Keep the probe due so it runs shortly after traffic stops if needed.
			if every > 0 && !sl.suspect[f] && !sl.recheck[f] && now.Sub(sl.heard[f]) < probeEveryUp {
				continue
			}
			sl.probedSuspect[f] = sl.suspect[f] && !sl.recheck[f]
			sl.lastProbe[f], sl.suspect[f], sl.recheck[f] = now, false, false
			sl.probing[f].Store(true)
			due = append(due, probeJob{sl, f})
		}
	}
	return due
}

