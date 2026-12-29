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
	probeEveryDown         = 60 * time.Second
	probeEveryDownPowerSav = 120 * time.Second // 2 minutes minimum for cellular/power-save recovery
	probeEverySuspect      = 60 * time.Second
	probeEverySuspectPS    = 120 * time.Second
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

// RunProbes uses zero-waste passive-first health monitoring: healthy links are NOT actively probed
// while traffic flows. The background ticker is stretched to 30s (and wakes instantly on probeWake).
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
				if ps {
					every = probeEveryDownPowerSav
				}
			case stateUp:
				needsRecheck := sl.failStrikes[f] >= 2 ||
					(!sl.timedOut[f].IsZero() && sl.timedOut[f].After(sl.lastSuccess[f]))
				if !needsRecheck {
					continue
				}
				every = probeEverySuspect
				if ps {
					every = probeEverySuspectPS
				}
			}
			if every == 0 || now.Sub(sl.lastProbe[f]) >= every {
				sl.lastProbe[f] = now
				sl.probing[f].Store(true)
				due = append(due, probeJob{sl, f})
			}
		}
	}
	return due
}

