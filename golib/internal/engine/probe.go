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
	probeTimeout       = 1500 * time.Millisecond
	probeEveryUp       = 6 * time.Second
	probeEveryUpIdle   = 25 * time.Second
	probeEveryDown     = 2 * time.Second
	probeEveryDownIdle = 10 * time.Second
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

// RunProbes checks every adapter's internet access and live latency per address family: new ones
// immediately, healthy ones every 6 s while active (25 s idle to save battery), and dead ones
// every 2 s while active (10 s idle) so they rejoin quickly.
func (s *Scheduler) RunProbes(stop <-chan struct{}) {
	t := time.NewTicker(time.Second)
	defer t.Stop()
	for {
		select {
		case <-stop:
			return
		case <-t.C:
		}
		for _, j := range s.probeDue() {
			go func() {
				defer j.sl.probing[j.f].Store(false)
				up, rtt := probe(j.sl, j.f)
				s.SetStateWithRtt(j.sl, j.f, up, rtt)
			}()
		}
	}
}

// probeDue returns the (slot, family) pairs that need a probe now and marks them in flight.
func (s *Scheduler) probeDue() []probeJob {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := s.now()
	idle := !s.hasActiveTrafficLocked()
	var due []probeJob
	for _, sl := range s.slots {
		if !sl.present {
			continue
		}
		for _, f := range []Family{Fam4, Fam6} {
			if sl.ip(f) == nil || sl.probing[f].Load() {
				continue
			}
			every := probeEveryUp
			if idle {
				every = probeEveryUpIdle
			}
			switch sl.state[f] {
			case stateUnknown:
				every = 0
			case stateDown:
				every = probeEveryDown
				if idle {
					every = probeEveryDownIdle
				}
			}
			if now.Sub(sl.lastProbe[f]) >= every {
				sl.lastProbe[f] = now
				sl.probing[f].Store(true)
				due = append(due, probeJob{sl, f})
			}
		}
	}
	return due
}

// hasActiveTrafficLocked reports whether any present slot has open flows or recent throughput.
// Caller holds s.mu.
func (s *Scheduler) hasActiveTrafficLocked() bool {
	for _, sl := range s.slots {
		if !sl.present {
			continue
		}
		if sl.active.Load() > 0 {
			return true
		}
		if sl.rateIn[Fam4]+sl.rateOut[Fam4]+sl.rateIn[Fam6]+sl.rateOut[Fam6] >= 1024 {
			return true
		}
	}
	return false
}
