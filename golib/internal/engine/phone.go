package engine

import (
	"math"
	"time"
)

// Phones / Cellular links (ported from upstream net-merge internal/engine/phone.go).
//
// A mobile modem has no fan, and waking it for probes, short keep-alives, or single lightweight
// connections keeps the 5G/LTE radio pinned in high-power RRC_CONNECTED tail state. For any link
// marked as a phone/cellular link (nics.Nic.Phone), three zero-speed-cost optimizations apply:
//
//   - Probes. A cellular link that is up is probed every probeEveryPhone (2 min) instead of every
//     15 s, and not at all while traffic keeps arriving over it (heard[f]). A connection that times
//     out brings the probe forward (Suspect), with exponential backoff so a dead remote server
//     cannot keep waking the radio.
//   - Keep-alives. Idle TCP connections pinned to cellular are kept alive every phoneKeepAlive
//     (2 min) instead of every 30 s so the modem can enter RRC_IDLE sleep.
//   - Standby. While non-cellular links (Wi-Fi) have room (< standbyFlows and < standbyRate) and
//     are at least as fast as cellular, new flows stay off cellular so chat messages, mail checks,
//     and DNS lookups never wake the modem. When cellular is faster, unmeasured, or Wi-Fi is busy,
//     cellular gets its full normal share immediately.
//
// Thermal cooling is opt-in (SetPhoneCooling, off by default): after coolBurst of heavy use,
// cellular is capped at coolMbps until it rests.
const (
	standbyFlows = 3
	standbyRate  = 125_000 // bytes/s (1 Mbit/s), catches UDP/QUIC streams that hold no TCP slot

	DefaultCoolMbps = 20
	coolBurst       = 3 * time.Minute
	coolRest        = 2
	coolWorking     = 0.8

	probeEveryPhone = 2 * time.Minute
	phoneKeepAlive  = 2 * time.Minute
	linkKeepAlive   = 30 * time.Second
)

// SetPhoneCooling switches cellular thermal/battery cooling on or off (off by default).
func (s *Scheduler) SetPhoneCooling(on bool) { s.coolOn.Store(on) }
func (s *Scheduler) PhoneCooling() bool      { return s.coolOn.Load() }

// SetCoolRate sets what a cellular link is held to after coolBurst of heavy use, in Mbit/s.
// 0 never holds it back.
func (s *Scheduler) SetCoolRate(mbitPerSec float64) {
	s.mu.Lock()
	s.coolMbps = math.Max(0, mbitPerSec)
	s.mu.Unlock()
}

// CoolRate returns the configured cooling rate in Mbit/s.
func (s *Scheduler) CoolRate() float64 {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.coolMbps
}

// keepAlive is the TCP keep-alive period for an upstream socket on this link.
func (s *Scheduler) keepAlive(sl *Slot) time.Duration {
	if sl.phone.Load() {
		return phoneKeepAlive
	}
	return linkKeepAlive
}

// standby removes cellular/phone links from pool for a new flow of family f, only when doing so
// costs no speed: the phone links have been measured, and at least one non-phone link in the pool
// is at least as fast and has room (< standbyFlows busy flows and < standbyRate bytes/s).
// The caller holds s.mu.
func (s *Scheduler) standby(pool []*Slot, f Family) []*Slot {
	if s.aggressiveSpeed {
		return pool // Max Speed: every link takes its share
	}
	var phone float64
	phones := 0
	for _, sl := range pool {
		if sl.phone.Load() {
			phone = math.Max(phone, sl.peak[f])
			phones++
		}
	}
	if phones == 0 || phones == len(pool) || phone < minMeasuredPeak {
		return pool
	}
	var others []*Slot
	var busy int64
	var rate float64
	for _, sl := range pool {
		if sl.phone.Load() || sl.peak[f] < phone {
			continue
		}
		others = append(others, sl)
		load := sl.busy(f)
		if load > 0 && sl.downloading(f) {
			return pool // a download is already running here: let the phone link help
		}
		busy += load + sl.busy(1-f)
		rate += sl.rate()
	}
	if len(others) == 0 || busy >= standbyFlows || rate >= standbyRate {
		return pool
	}
	return others
}

// A second request can arrive before the next one-second sample. A download split across that
// boundary should also wake a standby phone. Only combine samples if a live transfer spans both.
// (Upstream net-merge.) The caller holds Scheduler.mu.
func (sl *Slot) downloading(f Family) bool {
	pending := sl.bytesIn[f].Load() - sl.lastIn[f]
	if pending >= standbyRate {
		return true
	}
	// Credit at most one second at the previous download rate.
	if pending > 0 && sl.rateIn[f] >= float64(standbyRate-pending) {
		for a := range sl.flows[f] {
			if a.idle == 0 && a.last > 0 && a.bytes.Load() > a.last {
				return true
			}
		}
	}
	return false
}

// rate is what the engine relayed over this link in the last tick, both families, in bytes/s.
// The caller holds Scheduler.mu.
func (sl *Slot) rate() float64 {
	return sl.rateIn[Fam4] + sl.rateOut[Fam4] + sl.rateIn[Fam6] + sl.rateOut[Fam6]
}

// cool caps a cellular link after coolBurst of sustained heavy load when opt-in cooling is enabled.
// The caller holds s.mu.
func (s *Scheduler) cool(sl *Slot, dt time.Duration) {
	if !sl.present || !sl.phone.Load() || !s.coolOn.Load() || s.coolMbps <= 0 {
		if sl.heat != 0 || sl.cooling {
			sl.heat, sl.cooling = 0, false
			s.applyLimit(sl)
		}
		return
	}
	rate := math.Max(sl.rate(), sl.linkRateIn+sl.linkRateOut)
	coolRate := s.coolMbps * bytesPerMbit
	if rate >= coolWorking*coolRate {
		sl.heat = min(coolBurst, sl.heat+dt)
	} else {
		sl.heat = max(0, sl.heat-dt/coolRest)
	}
	switch {
	case !sl.cooling && sl.heat >= coolBurst:
		sl.cooling = true
		for f := range sl.peak {
			sl.peak[f] = math.Min(sl.peak[f], coolRate)
		}
	case sl.cooling && sl.heat <= coolBurst/2:
		sl.cooling = false
	}
	s.applyLimit(sl)
}

// applyLimit installs the lower of the user cap and the cooling cap on sl.
// The caller holds s.mu.
func (s *Scheduler) applyLimit(sl *Slot) {
	want := s.limits[sl.key]
	if sl.cooling && (want <= 0 || s.coolMbps < want) {
		want = s.coolMbps
	}
	if want != sl.limitMbps() {
		sl.setLimit(want)
	}
}

// Suspect records that a connection in this family timed out and brings the next probe forward,
// rate-limited by exponential suspectWait backoff (up to probeEveryPhone) so a dead remote host
// cannot repeatedly wake the cellular modem.
func (s *Scheduler) Suspect(sl *Slot, f Family) {
	s.mu.Lock()
	now := s.now()
	sl.timedOut[f] = now
	sl.lastFail[f] = now
	if sl.failStrikes[f] < 6 {
		sl.failStrikes[f]++
	}
	wake := false
	if sl.state[f] == stateUp && now.Sub(sl.lastProbe[f]) >= max(probeEveryUp, sl.suspectWait[f]) {
		sl.suspect[f] = true
		wake = true
	}
	s.mu.Unlock()
	if wake {
		s.wakeProbe()
	}
}

// suspectResult updates the exponential backoff after a probe brought forward by Suspect.
// The caller holds s.mu.
func (sl *Slot) suspectResult(f Family, up bool) {
	if !sl.probedSuspect[f] {
		return
	}
	sl.probedSuspect[f] = false
	if up {
		sl.suspectWait[f] = min(probeEveryPhone, max(2*probeEveryUp, 2*sl.suspectWait[f]))
	} else {
		sl.suspectWait[f] = 0
	}
}
