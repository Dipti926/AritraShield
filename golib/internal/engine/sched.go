package engine

import (
	"io"
	"math"
	"math/rand/v2"
	"net"
	"slices"
	"sync"
	"sync/atomic"
	"time"

	"netmerge-android/internal/nics"
)

// Family selects which address of a NIC a flow is pinned to. Load, speed and health are tracked
// per family because one link can behave very differently over each (e.g. a carrier hotspot that
// is fast over native IPv6 and slow over translated IPv4).
type Family int

const (
	Fam4 Family = iota
	Fam6
)

// linkState is the result of the internet probe: new adapters are "unknown" (still preferred
// over dead ones, so a probe that can't run never causes an outage) until the first probe lands.
type linkState int

const (
	stateUnknown linkState = iota
	stateUp
	stateDown
)

func (l linkState) String() string {
	return [...]string{"checking", "up", "no internet"}[l]
}

type slotAddr struct{ ip4, ip6 net.IP }

// Slot is a NIC plus its live counters. Counters are atomic so the data path never takes a lock.
type Slot struct {
	Name  string
	Index int
	key   string
	addr  atomic.Pointer[slotAddr]

	active, total, failed atomic.Int64 // active is across families (idle check on removal)
	actF                  [2]atomic.Int64
	bytesIn, bytesOut     [2]atomic.Int64
	probing               [2]atomic.Bool
	limit                 atomic.Pointer[limitPair] // nil = unlimited; see limit.go

	// guarded by Scheduler.mu
	weight          [2]float64
	present         bool
	state           [2]linkState
	lastProbe       [2]time.Time
	timedOut        [2]time.Time // when a connection in this family last timed out, see SetState
	downUntil       [2]time.Time
	lastIn, lastOut [2]int64
	rateIn, rateOut [2]float64 // bytes/s over the last tick
	peak            [2]float64 // observed capacity: max recent rateIn+rateOut
	flows           [2]map[*flowActivity]struct{}
	slowTransfers   [2]int           // recent bulk transfers that slowed together
	trialIn         [2]time.Duration // until one new transfer can test a slow link
	base            float64           // Android: the starting weight, from the system's speed estimate
	peakUp          [2]float64        // Android: like peak, for upload (rateOut) alone
	dest            [2]map[string]int // Android: open flows per group (see GroupKey)
	rttMs           [2]int64          // AritraShield: latest TCP handshake RTT from probe (ms)
	failStrikes     [2]int64          // AritraShield: recent connection/timeout failure strikes
	lastFail        [2]time.Time      // AritraShield: timestamp of last strike for decay
	lastSuccess     [2]time.Time      // AritraShield: timestamp of last successful real-traffic connect/probe

	// Upstream net-merge cellular/phone power-saving state (see phone.go).
	phone         atomic.Bool      // true for cellular/mobile data links
	heard         [2]time.Time     // last tick real bytes arrived in this family (skips probing)
	suspect       [2]bool          // timeout asked for an earlier probe
	probedSuspect [2]bool          // current in-flight probe was triggered by Suspect
	suspectWait   [2]time.Duration // exponential backoff before next Suspect-triggered probe
	recheck       [2]bool          // failed probe deferred while link was busy
	heat          time.Duration    // thermal/battery burst accumulator for opt-in cooling
	cooling       bool             // true while cellular link is held at coolMbps

	// The adapter's total traffic from the OS's counters (all apps, not only net-merge's flows).
	linkIn, linkOut         uint64
	linkRateIn, linkRateOut float64
	linkPrimed              bool

	// Android: open flows on this slot, so they can be closed the moment its network goes away
	// (see CloseGone). Keys are io.Closer.
	conns sync.Map
}

// flowActivity separates recent data transfer from long-lived idle sockets. Byte
// accounting is lock-free; membership and sampled activity are guarded by mu.
type flowActivity struct {
	bytes    atomic.Int64
	last     int64
	idle     time.Duration
	key      string // the group it counts in (see GroupKey)
	bulkRate float64
	slowFor  time.Duration
}

const (
	flowIdleAfter = 2 * time.Second
	dropFactor    = 4
)

// A socket with no data is usually idle. Remember a sharp fall from a bulk transfer long enough
// to tell a stall from an idle socket. A delayed tick counts as one sample. Forget old stalls after
// one probe interval so idle sockets cannot sideline a link indefinitely. (Upstream net-merge.)
func (a *flowActivity) sampleProgress(rate float64, dt time.Duration) {
	if a.bulkRate < standbyRate || rate*dropFactor >= a.bulkRate ||
		(rate < 8<<10 && a.slowFor >= probeEveryUp) {
		a.bulkRate, a.slowFor = rate, 0
		return
	}
	a.slowFor += min(dt, time.Second)
}

func (a *flowActivity) slowed() bool { return a.slowFor >= flowIdleAfter }

func (s *Scheduler) track(sl *Slot, f Family) *flowActivity { return s.trackKey(sl, f, "") }

func (s *Scheduler) trackKey(sl *Slot, f Family, key string) *flowActivity {
	s.mu.Lock()
	defer s.mu.Unlock()
	a := &flowActivity{key: key}
	if sl.flows[f] == nil {
		sl.flows[f] = make(map[*flowActivity]struct{})
	}
	sl.flows[f][a] = struct{}{}
	return a
}

func (s *Scheduler) untrack(sl *Slot, f Family, a *flowActivity) {
	s.mu.Lock()
	if _, ok := sl.flows[f][a]; ok && a.slowed() {
		sl.slowTransfers[f]--
	}
	delete(sl.flows[f], a)
	s.mu.Unlock()
}

func (sl *Slot) busy(f Family) int64 {
	// Acquired but not yet tracked flows are connecting, and must count too.
	n := max(int64(0), sl.actF[f].Load()-int64(len(sl.flows[f])))
	bulk := sl.bytesIn[f].Load()-sl.lastIn[f] >= standbyRate
	for a := range sl.flows[f] {
		// A previously idle connection may already be carrying a large response again before
		// Tick gets a chance to reset its idle time.
		if a.idle < flowIdleAfter || bulk && a.bytes.Load()-a.last >= standbyRate {
			n++
		}
	}
	return n
}

// busySiblings counts this group's flows on the slot that are connecting or moving data. Idle ones
// don't count: an app's silent API connection must not push its download onto a slower network.
func (sl *Slot) busySiblings(f Family, key string) int {
	n := sl.dest[f][key]
	if n == 0 {
		return 0
	}
	for a := range sl.flows[f] {
		if a.key == key && a.idle >= flowIdleAfter {
			n--
		}
	}
	return n
}

func (sl *Slot) ip(f Family) net.IP {
	a := sl.addr.Load()
	if f == Fam6 {
		return a.ip6
	}
	return a.ip4
}

type SlotStats struct {
	Name              string
	IP                string
	IP6               string
	State             string // IPv4 probe state, "-" if the adapter has no IPv4
	State6            string
	Weight, Weight6   float64
	Present           bool
	Active, Total     int64
	Failed            int64
	BytesIn, BytesOut int64
	RateIn, RateOut   float64 // through net-merge, both families summed (bytes/s)
	LinkIn, LinkOut   float64 // through the adapter by any app, from the OS's counters (bytes/s)
	Peak, Peak6       float64
	LimitMbps         float64 // cap in Mbit/s, 0 = unlimited
	RttMs             int64   // AritraShield: latest measured TCP handshake RTT (ms)
	Phone             bool    // upstream net-merge: true for cellular / mobile data links
	CoolMbps          float64 // upstream net-merge: active cooling cap when lower than LimitMbps, 0 = none
}

// Scheduler uses weighted least-busy-flows per address family. Automatic mode
// discounts idle TCP sockets; static mode
// retains weighted least-open-flows. Data transfer accounting stays lock-free.
type Scheduler struct {
	mu     sync.Mutex
	slots  []*Slot
	auto   bool
	limits map[string]float64 // adapter name -> Mbit/s, 0 or absent = unlimited
	// Upstream net-merge opt-in cellular cooling (off by default).
	coolOn   atomic.Bool
	coolMbps float64
	// Android: while traffic is mostly upload, auto weights follow each network's upload speed.
	uploading bool
	// AritraShield: when non-empty (Failover mode), prefer this adapter if it is healthy.
	primaryOnly string
	// AritraShield: aggressive speed+RTT allocation (sends most traffic to the fastest link immediately).
	aggressiveSpeed bool
	// AritraShield: when true (screen off), reduce wakeups and prefer the single lowest-power healthy link.
	powerSave atomic.Bool
	// AritraShield: wakes RunProbes immediately when links are added or fail.
	probeWake chan struct{}
	now       func() time.Time
}

// SetAggressiveSpeed enables fast-reacting speed + RTT weighted allocation.
func (s *Scheduler) SetAggressiveSpeed(on bool) {
	s.mu.Lock()
	s.aggressiveSpeed = on
	s.mu.Unlock()
}

// SetPowerSave toggles screen-off low-power mode (prefers Wi-Fi / lowest-latency single link).
func (s *Scheduler) SetPowerSave(on bool) {
	s.powerSave.Store(on)
}

func (s *Scheduler) PowerSave() bool {
	return s.powerSave.Load()
}

func (s *Scheduler) wakeProbe() {
	if s.probeWake == nil {
		return
	}
	select {
	case s.probeWake <- struct{}{}:
	default:
	}
}

// SetPrimaryOnly restricts healthy selection to the named adapter when non-empty,
// falling back immediately to other healthy adapters if the primary fails probes or drops.
func (s *Scheduler) SetPrimaryOnly(name string) {
	s.mu.Lock()
	s.primaryOnly = name
	s.mu.Unlock()
}

func NewScheduler(nics []nics.Nic) *Scheduler {
	s := &Scheduler{
		now:       time.Now,
		probeWake: make(chan struct{}, 1),
		coolMbps:  DefaultCoolMbps,
	}
	s.Update(nics)
	return s
}

// SetAuto makes Tick derive weights from observed throughput instead of the static ones.
func (s *Scheduler) SetAuto(on bool) {
	s.mu.Lock()
	s.auto = on
	s.mu.Unlock()
}

// SetLimit caps an adapter at mbitPerSec Mbit/s across all of its flows and both address families;
// 0 removes the cap. Saved in the scheduler, so an adapter that is unplugged and comes back keeps it.
func (s *Scheduler) SetLimit(name string, mbitPerSec float64) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.limits == nil {
		s.limits = map[string]float64{}
	}
	if mbitPerSec <= 0 {
		delete(s.limits, name)
	} else {
		s.limits[name] = mbitPerSec
	}
	for _, sl := range s.slots {
		if sl.key == name {
			s.applyLimit(sl)
		}
	}
}

// SetLimits replaces every cap, e.g. with what was saved on disk at startup.
func (s *Scheduler) SetLimits(limits map[string]float64) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.limits = make(map[string]float64, len(limits))
	for name, mbitPerSec := range limits {
		if name != "" && mbitPerSec > 0 {
			s.limits[name] = mbitPerSec
		}
	}
	for _, sl := range s.slots {
		s.applyLimit(sl)
	}
}

// Limits returns the caps by adapter name in Mbit/s, for saving and for `net-merge status`.
func (s *Scheduler) Limits() map[string]float64 {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := make(map[string]float64, len(s.limits))
	for name, mbitPerSec := range s.limits {
		out[name] = mbitPerSec
	}
	return out
}

func normAddr(n nics.Nic) *slotAddr {
	a := &slotAddr{}
	if n.IP != nil {
		a.ip4 = n.IP.To4()
	}
	if n.IP6 != nil && n.IP6.To4() == nil {
		a.ip6 = n.IP6
	}
	return a
}

// Update applies a re-scan: keeps counters of known NICs, picks up changed addresses (DHCP
// renewal, a new IPv6 prefix), adds new ones (a tether plugged in later), and drops vanished
// ones once their last flow ends. Adapters are keyed by name.
func (s *Scheduler) Update(nics []nics.Nic) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, sl := range s.slots {
		sl.present = false
	}
	for _, n := range nics {
		na := normAddr(n)
		var found *Slot
		for _, sl := range s.slots {
			if sl.key == n.Name {
				found = sl
				break
			}
		}
		if found == nil {
			sl := &Slot{Name: n.Name, Index: n.Index, key: n.Name, weight: [2]float64{n.Weight, n.Weight}, base: n.Weight, present: true}
			sl.phone.Store(n.Phone)
			sl.addr.Store(na)
			s.applyLimit(sl)
			s.slots = append(s.slots, sl)
			continue
		}
		found.present = true
		found.phone.Store(n.Phone)
		found.base = n.Weight
		if !s.auto {
			found.weight = [2]float64{n.Weight, n.Weight}
		}
		old := found.addr.Load()
		for _, f := range []Family{Fam4, Fam6} {
			changed := !old.ip4.Equal(na.ip4)
			if f == Fam6 {
				changed = !old.ip6.Equal(na.ip6)
			}
			if changed {
				found.state[f] = stateUnknown
				found.lastProbe[f], found.downUntil[f] = time.Time{}, time.Time{}
				found.heard[f] = time.Time{}
				found.suspect[f], found.probedSuspect[f], found.recheck[f] = false, false, false
				found.suspectWait[f] = 0
				found.failStrikes[f] = 0
				found.peak[f] = 0
				if s.auto {
					found.weight[f] = 1
				}
			}
		}
		if !old.ip4.Equal(na.ip4) || !old.ip6.Equal(na.ip6) {
			found.addr.Store(na)
		}
	}
	kept := s.slots[:0]
	for _, sl := range s.slots {
		if sl.present || sl.active.Load() > 0 {
			kept = append(kept, sl)
		}
	}
	s.slots = kept
	s.wakeProbe()
}

// A NIC counts as measured once it has carried this much (bytes/s, about 0.4 Mbit/s).
const minMeasuredPeak = 50_000

// MinWeight is the smallest weight a network gets once measured: never less than half a share of
// new connections. A measured rate is what a network carried, not what it can carry. A network that
// is lightly used decays toward that small rate, then gets fewer connections, so its rate stays small
// and it never recovers. Capping the skew at 2:1 keeps both networks in use. (Android; PC uses 0.05.)
const MinWeight = 0.5

// Tick samples flow activity and throughput per family. Automatic weights follow
// smoothed capacity estimates (floored at MinWeight). Until all links are measured,
// weights stay equal. Quiet links retain capacity, while stale low estimates
// recover up to half the best link's capacity so they can be measured again.
func (s *Scheduler) Tick(dt time.Duration) {
	if dt <= 0 {
		return
	}
	// nics.Octets calls into the OS, so read the counters on a snapshot of the slots without s.mu
	// (it would stall AcquireFor and Update) and take the lock only to store the results.
	s.mu.Lock()
	slots := append([]*Slot(nil), s.slots...)
	s.mu.Unlock()

	type sample struct {
		in, out uint64
		ok      bool
	}

	samples := make([]sample, len(slots))
	for i, sl := range slots {
		in, out, ok := nics.Octets(sl.Index)
		samples[i] = sample{in, out, ok}
	}

	s.mu.Lock()
	defer s.mu.Unlock()
	sec := dt.Seconds()
	for i, sl := range slots {
		in, out, ok := samples[i].in, samples[i].out, samples[i].ok
		if !sl.present || !ok {
			sl.linkRateIn, sl.linkRateOut, sl.linkPrimed = 0, 0, false
			continue
		}
		if sl.linkPrimed && in >= sl.linkIn && out >= sl.linkOut { // counters can reset when an adapter reconnects
			sl.linkRateIn = float64(in-sl.linkIn) / sec
			sl.linkRateOut = float64(out-sl.linkOut) / sec
		}
		sl.linkIn, sl.linkOut, sl.linkPrimed = in, out, true
	}
	// Which way is traffic mostly going right now? Hysteresis keeps it from flapping.
	var totIn, totOut float64
	for _, sl := range s.slots {
		for _, f := range []Family{Fam4, Fam6} {
			totIn += float64(sl.bytesIn[f].Load()-sl.lastIn[f]) / sec
			totOut += float64(sl.bytesOut[f].Load()-sl.lastOut[f]) / sec
		}
	}
	switch {
	case totOut > minMeasuredPeak && totOut > 1.5*totIn:
		s.uploading = true
	case totIn > 1.5*totOut:
		s.uploading = false
	}
	for _, f := range []Family{Fam4, Fam6} {
		var maxPeak, maxUp float64
		live, measured := 0, true
		idle := map[*Slot]bool{}
		// How many flows each network is moving data on, and the average over the live ones.
		var busySum, busyN int64
		for _, sl := range s.slots {
			sl.slowTransfers[f] = 0
			for a := range sl.flows[f] {
				n := a.bytes.Load()
				a.sampleProgress(float64(n-a.last)/sec, dt)
				if a.slowed() {
					sl.slowTransfers[f]++
				}
				if n != a.last {
					a.idle = 0
				} else {
					a.idle += dt
				}
				a.last = n
			}
			// Two server-limited downloads could mimic a slow link. Let one new flow try it
			// again each probe interval, even if they persist.
			if sl.slowTransfers[f] < 2 {
				sl.trialIn[f] = probeEveryUp
			} else {
				sl.trialIn[f] = max(0, sl.trialIn[f]-min(dt, time.Second))
			}
			if sl.present && sl.ip(f) != nil {
				busySum += sl.busy(f)
				busyN++
			}
		}
		for _, sl := range s.slots {
			in, out := sl.bytesIn[f].Load(), sl.bytesOut[f].Load()
			if in > sl.lastIn[f] {
				sl.heard[f] = s.now()
			}
			sl.rateIn[f] = float64(in-sl.lastIn[f]) / sec
			sl.rateOut[f] = float64(out-sl.lastOut[f]) / sec
			sl.lastIn[f], sl.lastOut[f] = in, out
			r := sl.rateIn[f] + sl.rateOut[f]
			// A network given fewer busy flows than the others only shows what those flows asked for,
			// not what it can carry. Letting that lower its estimate starves it: a lower weight brings
			// fewer flows, which keep the estimate low. So a falling sample only counts on a network
			// carrying at least its share; a rising one always does.
			fairShare := busyN == 0 || sl.busy(f)*busyN >= busySum
			if r >= minMeasuredPeak && r >= 0.05*sl.peak[f] && (r >= sl.peak[f] || fairShare) {
				if sl.peak[f] == 0 {
					sl.peak[f] = r
				} else {
					// Near-dynamic ramp-up in aggressive speed mode so the faster link dominates immediately.
					tau := 2.0
					if s.aggressiveSpeed {
						tau = 0.5
					}
					if r < sl.peak[f] {
						if s.aggressiveSpeed {
							tau = 5.0
						} else {
							tau = 30
						}
					}
					sl.peak[f] += (r - sl.peak[f]) * (1 - math.Exp(-sec/tau))
				}
			} else {
				idle[sl] = true
			}
			sl.capPeak(f)
			if sl.rateOut[f] >= 0.05*sl.peakUp[f] {
				sl.peakUp[f] = math.Max(sl.rateOut[f], sl.peakUp[f]*0.97)
			}
			if !sl.present || sl.ip(f) == nil {
				continue
			}
			live++
			maxPeak = math.Max(maxPeak, sl.peak[f])
			maxUp = math.Max(maxUp, sl.peakUp[f])
		}
		// The same recovery for the upload estimate, so a network starved of upload flows is
		// measured again.
		for _, sl := range s.slots {
			if sl.present && sl.ip(f) != nil && sl.peakUp[f] > 0 && sl.rateOut[f] < 0.05*sl.peakUp[f] {
				sl.peakUp[f] = math.Min(sl.peakUp[f]*1.03, math.Max(sl.peakUp[f], 0.5*maxUp))
			}
		}
		// An idle link may have a pessimistic estimate. Let it recover, but never
		// raise it above half the best link just because no traffic is flowing.
		for sl := range idle {
			if sl.present && sl.ip(f) != nil && sl.peak[f] > 0 {
				sl.peak[f] = math.Min(sl.peak[f]*1.03, math.Max(sl.peak[f], 0.5*maxPeak))
				sl.capPeak(f)
			}
		}
		for _, sl := range s.slots {
			if sl.present && sl.ip(f) != nil && sl.peak[f] < minMeasuredPeak {
				measured = false
			}
		}
		upMeasured := maxUp > 0
		for _, sl := range s.slots {
			if sl.present && sl.ip(f) != nil && sl.peakUp[f] < minMeasuredPeak/2 {
				upMeasured = false
			}
		}
		if !s.auto {
			continue
		}
		// Compute lowest observed RTT among live links for instant latency-biased weights.
		var minRtt int64
		for _, sl := range s.slots {
			if sl.present && sl.ip(f) != nil && sl.rttMs[f] > 0 {
				if minRtt == 0 || sl.rttMs[f] < minRtt {
					minRtt = sl.rttMs[f]
				}
			}
		}
		activeFloor := MinWeight
		if s.aggressiveSpeed {
			activeFloor = 0.10
		}
		for _, sl := range s.slots {
			if !sl.present || sl.ip(f) == nil {
				continue
			}
			// Decay failure strikes automatically after 12s without errors.
			if sl.failStrikes[f] > 0 && s.now().Sub(sl.lastFail[f]) >= 12*time.Second {
				sl.failStrikes[f]--
				sl.lastFail[f] = s.now()
			}
			var w float64
			effFloor := activeFloor
			switch {
			case live < 2 || !measured:
				w = sl.base
				if w <= 0 {
					w = 1
				}
				// Before throughput is measured, bias toward lower-latency link immediately.
				if s.aggressiveSpeed && minRtt > 0 && sl.rttMs[f] > 0 {
					rttRatio := float64(minRtt) / float64(sl.rttMs[f])
					w = math.Max(activeFloor, w*rttRatio)
				}
			case s.uploading && upMeasured:
				fl := sl.floor(maxUp)
				if s.aggressiveSpeed && sl.limitMbps() == 0 {
					fl = activeFloor
				}
				effFloor = fl
				w = math.Max(fl, sl.peakUp[f]/maxUp)
			default:
				fl := sl.floor(maxPeak)
				if s.aggressiveSpeed && sl.limitMbps() == 0 {
					fl = activeFloor
				}
				effFloor = fl
				w = math.Max(fl, sl.peak[f]/maxPeak)
			}
			// Penalize heavily when RTT spikes above 250ms or recent connection/timeout strikes occurred.
			if s.aggressiveSpeed && sl.rttMs[f] > 250 {
				w *= math.Max(0.2, 250.0/float64(sl.rttMs[f]))
			}
			if sl.failStrikes[f] > 0 {
				w *= math.Pow(0.55, float64(min(sl.failStrikes[f], 4)))
			}
			sl.weight[f] = math.Max(effFloor, w)
		}
	}
	for _, sl := range s.slots {
		s.cool(sl, dt)
	}
}

// HasActiveTraffic reports whether any slot currently has open flows or moved bytes on the last tick.
// Used by netmerge.tick() to stretch background sampling from 1 s to 5-15 s while completely idle.
func (s *Scheduler) HasActiveTraffic() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, sl := range s.slots {
		if sl.active.Load() > 0 || sl.rate() > 0 {
			return true
		}
	}
	return false
}

// capPeak keeps a capped network's estimate at its cap. It can't carry more, yet its estimate would
// creep up: its low weight gives it fewer busy flows than the others, so its falling samples are set
// aside (see fairShare), and the idle recovery raises it by 3% a tick. The caller holds s.mu.
func (sl *Slot) capPeak(f Family) {
	if lim := sl.limitMbps(); lim > 0 {
		sl.peak[f] = math.Min(sl.peak[f], lim*bytesPerMbit)
		sl.peakUp[f] = math.Min(sl.peakUp[f], lim*bytesPerMbit)
	}
}

// floor is the lowest weight for this network, given the best network's estimate. A capped network
// is slow on purpose, so MinWeight must not lift it back to a third of the new connections.
func (sl *Slot) floor(best float64) float64 {
	if lim := sl.limitMbps(); lim > 0 && best > 0 {
		return math.Max(0.05, math.Min(MinWeight, lim*bytesPerMbit/best))
	}
	return MinWeight
}

// Acquire picks an IPv4 NIC for a new flow, skipping the ones in skip. The caller must Release it.
func (s *Scheduler) Acquire(skip map[string]struct{}) *Slot { return s.AcquireFor(Fam4, skip) }
func (s *Scheduler) Release(sl *Slot)                       { s.ReleaseFor(sl, Fam4) }

// AcquireFor picks a NIC that has an address of the given family.
func (s *Scheduler) AcquireFor(f Family, skip map[string]struct{}) *Slot {
	return s.AcquireDest(f, skip, "")
}

// AcquireDest is AcquireFor for a flow in a group (see GroupKey). An app's parallel connections are
// usually one job, so while the group has flows moving data, the next one goes to the network with
// the fewest of them, with weights counting no more than 2:1. Otherwise it is placed by the normal
// score, so a lone download goes to the fastest network. Release it with ReleaseDest and the same key.
func (s *Scheduler) AcquireDest(f Family, skip map[string]struct{}, dest string) *Slot {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := s.now()
	// Tiers: 0 = probed up, 1 = not probed yet, 2 = probe failed or link error cooldown.
	// Only the best non-empty tier is used, so a dead tether gets no flows but, if every NIC
	// looks dead, flows still go somewhere rather than nowhere.
	var tiers [3][]*Slot
	for _, sl := range s.slots {
		if !sl.present || sl.ip(f) == nil {
			continue
		}
		if _, no := skip[sl.key]; no {
			continue
		}
		t := 1
		switch {
		case now.Before(sl.downUntil[f]) || sl.state[f] == stateDown:
			t = 2
		case sl.state[f] == stateUp:
			t = 0
		}
		tiers[t] = append(tiers[t], sl)
	}
	var pool []*Slot
	for _, tier := range tiers {
		if len(tier) > 0 {
			pool = tier
			break
		}
	}
	if len(pool) == 0 {
		return nil
	}
	if s.primaryOnly != "" {
		for _, sl := range pool {
			if sl.key == s.primaryOnly {
				pool = []*Slot{sl}
				break
			}
		}
	} else if s.powerSave.Load() && len(pool) > 1 {
		var preferred *Slot
		for _, sl := range pool {
			if sl.key == "Wi-Fi" {
				preferred = sl
				break
			}
		}
		if preferred == nil {
			preferred = pool[0]
			for _, sl := range pool[1:] {
				if sl.rttMs[f] > 0 && (preferred.rttMs[f] == 0 || sl.rttMs[f] < preferred.rttMs[f]) {
					preferred = sl
				}
			}
		}
		pool = []*Slot{preferred}
	}
	if s.auto && len(pool) > 1 {
		pool = preferProgress(pool, f)
	}
	pool = s.standby(pool, f)
	// Random start so ties don't resonate with the arrival pattern (a rotating counter can
	// lock onto e.g. "every third flow is a short DNS-like one" and starve an adapter).
	var maxW float64
	siblings := false
	for _, sl := range pool {
		maxW = math.Max(maxW, sl.weight[f])
		if dest != "" && sl.busySiblings(f, dest) > 0 {
			siblings = true
		}
	}
	start := rand.IntN(len(pool))
	var best *Slot
	bestScore, bestSib := math.Inf(1), 0
	sibFloor := MinWeight
	if s.aggressiveSpeed {
		sibFloor = 0.10
	}
	for i := range pool {
		sl := pool[(start+i)%len(pool)]
		var score float64
		sib := 0
		if siblings && maxW > 0 {
			sib = sl.busySiblings(f, dest)
			score = float64(sib+1) / math.Max(sl.weight[f]/maxW, sibFloor)
		} else {
			load := sl.actF[f].Load()
			if s.auto {
				load = sl.busy(f)
			}
			score = float64(load+1) / sl.weight[f]
		}
		betterTie := score == bestScore && (
			(s.aggressiveSpeed && sl.rttMs[f] > 0 && best != nil && (best.rttMs[f] == 0 || sl.rttMs[f] < best.rttMs[f])) ||
				(siblings && sib < bestSib))
		if score < bestScore || betterTie {
			best, bestScore, bestSib = sl, score, sib
		}
	}
	if best.slowTransfers[f] >= 2 {
		best.trialIn[f] = probeEveryUp
	}
	best.active.Add(1)
	best.actF[f].Add(1)
	best.total.Add(1)
	if dest != "" {
		if best.dest[f] == nil {
			best.dest[f] = map[string]int{}
		}
		best.dest[f][dest]++
	}
	return best
}

// Only divert new flows when several transfers collapse together and another eligible link is
// still delivering data. Learned speeds, probe state and the fallback path stay intact. The pool
// belongs to this acquisition. (Upstream net-merge.)
func preferProgress(pool []*Slot, f Family) []*Slot {
	var best float64
	var slowed bool
	for _, sl := range pool {
		if sl.slowTransfers[f] >= 2 {
			slowed = true
		} else if sl.limit.Load() == nil {
			best = max(best, sl.rateIn[f])
		}
	}
	if !slowed || best < standbyRate {
		return pool
	}
	return slices.DeleteFunc(pool, func(sl *Slot) bool {
		return sl.slowTransfers[f] >= 2 && sl.trialIn[f] > 0 && sl.limit.Load() == nil &&
			dropFactor*(sl.rateIn[f]+sl.rateOut[f]) < min(best, sl.peak[f])
	})
}

// V6Usable reports whether any adapter can currently carry IPv6.
func (s *Scheduler) V6Usable() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, sl := range s.slots {
		if sl.present && sl.ip(Fam6) != nil && sl.state[Fam6] != stateDown {
			return true
		}
	}
	return false
}

// V6CoversAll reports whether every adapter that can carry IPv4 can also carry IPv6, i.e. whether
// balancing IPv6 flows would use the same set of adapters as IPv4 does. If not, IPv6 would funnel
// everything onto the adapters that have it.
func (s *Scheduler) V6CoversAll() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	any6 := false
	for _, sl := range s.slots {
		if !sl.present {
			continue
		}
		has6 := sl.ip(Fam6) != nil && sl.state[Fam6] != stateDown
		if has6 {
			any6 = true
		}
		if sl.ip(Fam4) != nil && sl.state[Fam4] != stateDown && !has6 {
			return false
		}
	}
	return any6
}

func (s *Scheduler) ReleaseFor(sl *Slot, f Family) {
	sl.active.Add(-1)
	sl.actF[f].Add(-1)
}

// ReleaseDest frees a slot taken with AcquireDest.
func (s *Scheduler) ReleaseDest(sl *Slot, f Family, dest string) {
	s.ReleaseFor(sl, f)
	if dest == "" {
		return
	}
	s.mu.Lock()
	if sl.dest[f][dest] <= 1 {
		delete(sl.dest[f], dest)
	} else {
		sl.dest[f][dest]--
	}
	s.mu.Unlock()
}

// CloseGone closes every open flow on a network that is no longer present. Without this, flows on
// a network that was just switched off hang until they time out, and apps wait with them instead of
// reconnecting over the networks that are left. (Android addition.)
func (s *Scheduler) CloseGone() int {
	s.mu.Lock()
	var gone []*Slot
	for _, sl := range s.slots {
		if !sl.present {
			gone = append(gone, sl)
		}
	}
	s.mu.Unlock()
	n := 0
	for _, sl := range gone {
		sl.conns.Range(func(k, _ any) bool {
			k.(io.Closer).Close()
			n++
			return true
		})
	}
	return n
}

// SetState records a probe result. A passing probe also clears any link-error cooldown. A failed
// one is set aside while the network is busy: a full network answers too late to pass the probe, and
// marking it down would stop new connections on it in the middle of a download. The next probe comes
// probeEveryUp later as usual.
//
// Data in the probed family proves that family works. Data in the other family only shows that the
// network is full, so it vouches for this family only until a real connection in it times out as well.
func (s *Scheduler) SetState(sl *Slot, f Family, up bool) {
	s.SetStateWithRtt(sl, f, up, 0)
}

func (s *Scheduler) SetStateWithRtt(sl *Slot, f Family, up bool, rttMs int64) {
	s.mu.Lock()
	// probeDue stamps lastProbe before starting a probe and won't start another while
	// it's in flight. A reset in between means the address or config changed.
	if sl.probing[f].Load() && sl.lastProbe[f].IsZero() {
		s.mu.Unlock()
		return
	}
	was := sl.state[f]
	switch {
	case up:
		sl.state[f] = stateUp
		sl.downUntil[f] = time.Time{}
		sl.lastSuccess[f] = s.now()
		sl.suspectResult(f, true)
		if sl.failStrikes[f] > 0 {
			sl.failStrikes[f]--
		}
		if rttMs > 0 {
			if sl.rttMs[f] == 0 {
				sl.rttMs[f] = rttMs
			} else {
				// Fast EWMA for responsive latency tracking
				sl.rttMs[f] = (sl.rttMs[f] + rttMs*2) / 3
			}
		}
	case sl.busyCarrying() && (sl.carrying(f) || s.now().Sub(sl.timedOut[f]) >= timedOutMemory):
		// set aside while busy; re-probe soon without flapping stateDown
		sl.recheck[f] = true
		sl.probedSuspect[f] = false
	default:
		sl.state[f] = stateDown
		sl.rttMs[f] = 0
		sl.suspectResult(f, false)
	}
	nowState := sl.state[f]
	name := sl.Name
	s.mu.Unlock()
	if was != nowState && (nowState == stateUp || nowState == stateDown) {
		fam := "IPv4"
		if f == Fam6 {
			fam = "IPv6"
		}
		RecordEvent("INFO", "LINK", name+" ("+fam+") → "+nowState.String())
	}
}

// RecordSuccessRtt passively updates link health and latency from a real TCP handshake,
// eliminating the need for periodic background probe pings on healthy links.
func (s *Scheduler) RecordSuccessRtt(sl *Slot, f Family, rttMs int64) {
	s.mu.Lock()
	now := s.now()
	was := sl.state[f]
	if was == stateDown {
		sl.state[f] = stateUp
	}
	sl.downUntil[f] = time.Time{}
	sl.lastSuccess[f] = now
	sl.heard[f] = now
	sl.suspect[f] = false
	sl.suspectWait[f] = 0
	if sl.failStrikes[f] > 0 {
		sl.failStrikes[f]--
	}
	if rttMs > 0 {
		if sl.rttMs[f] == 0 {
			sl.rttMs[f] = rttMs
		} else {
			sl.rttMs[f] = (sl.rttMs[f] + rttMs*2) / 3
		}
	}
	name := sl.Name
	nowState := sl.state[f]
	s.mu.Unlock()
	if was == stateDown && nowState == stateUp {
		fam := "IPv4"
		if f == Fam6 {
			fam = "IPv6"
		}
		RecordEvent("INFO", "LINK", name+" ("+fam+") → up")
	}
}

// AcquireBestLatency picks the healthiest, lowest-latency slot for DNS and small control requests.
func (s *Scheduler) AcquireBestLatency(f Family, skipKey string) *Slot {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := s.now()
	var best *Slot
	bestTier := 99
	bestRtt := int64(1 << 30)
	for _, sl := range s.slots {
		if !sl.present || sl.ip(f) == nil || (skipKey != "" && sl.key == skipKey) {
			continue
		}
		tier := 1
		switch {
		case now.Before(sl.downUntil[f]) || sl.state[f] == stateDown:
			tier = 2
		case sl.state[f] == stateUp:
			tier = 0
		}
		rtt := sl.rttMs[f]
		if rtt <= 0 {
			rtt = 500
		}
		// Add penalty per recent failure strike so flaky links are avoided immediately for DNS.
		effRtt := rtt + sl.failStrikes[f]*120
		if tier < bestTier || (tier == bestTier && effRtt < bestRtt) {
			best, bestTier, bestRtt = sl, tier, effRtt
		}
	}
	return best
}

// timedOutMemory is how long a timed-out connection counts against its family's next probe:
// matches upstream net-merge (2 * probeEveryUp = 30s).
const timedOutMemory = 2 * probeEveryUp

// busyCarrying reports whether net-merge is moving real data over the network: receiving it, or
// sending it while the acknowledgements come back (about 1% or more, from the OS's counters).
// The caller holds Scheduler.mu.
func (sl *Slot) busyCarrying() bool {
	in := sl.rateIn[Fam4] + sl.rateIn[Fam6]
	out := sl.rateOut[Fam4] + sl.rateOut[Fam6]
	return in >= minMeasuredPeak || out >= minMeasuredPeak && sl.linkRateIn >= out/100
}

// carrying is busyCarrying for one address family. The caller holds Scheduler.mu.
func (sl *Slot) carrying(f Family) bool {
	return sl.rateIn[f] >= minMeasuredPeak || sl.rateOut[f] >= minMeasuredPeak && sl.linkRateIn >= sl.rateOut[f]/100
}

// Fail sidelines a NIC whose link itself is broken (for one address family).
func (s *Scheduler) Fail(sl *Slot, f Family, cooldown time.Duration) {
	s.mu.Lock()
	sl.downUntil[f] = s.now().Add(cooldown)
	sl.lastFail[f] = s.now()
	sl.failStrikes[f] = min(sl.failStrikes[f]+2, 6)
	name := sl.Name
	s.mu.Unlock()
	sl.failed.Add(1)
	s.wakeProbe()
	RecordEvent("WARN", "FAIL", name+" sidelined for "+cooldown.String())
}

func (s *Scheduler) Snapshot() []SlotStats {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := make([]SlotStats, 0, len(s.slots))
	for _, sl := range s.slots {
		a := sl.addr.Load()
		rtt := sl.rttMs[Fam4]
		if sl.rttMs[Fam6] > 0 && (rtt == 0 || sl.rttMs[Fam6] < rtt) {
			rtt = sl.rttMs[Fam6]
		}
		st := SlotStats{
			Name: sl.Name, State: "-", State6: "-", Present: sl.present,
			Weight: sl.weight[Fam4], Weight6: sl.weight[Fam6],
			Active: sl.active.Load(), Total: sl.total.Load(), Failed: sl.failed.Load(),
			BytesIn:  sl.bytesIn[Fam4].Load() + sl.bytesIn[Fam6].Load(),
			BytesOut: sl.bytesOut[Fam4].Load() + sl.bytesOut[Fam6].Load(),
			RateIn:   sl.rateIn[Fam4] + sl.rateIn[Fam6], RateOut: sl.rateOut[Fam4] + sl.rateOut[Fam6],
			LinkIn: sl.linkRateIn, LinkOut: sl.linkRateOut,
			Peak: sl.peak[Fam4], Peak6: sl.peak[Fam6],
			LimitMbps: s.limits[sl.key],
			RttMs:     rtt,
			Phone:     sl.phone.Load(),
		}
		if sl.cooling && (st.LimitMbps <= 0 || s.coolMbps < st.LimitMbps) {
			st.CoolMbps = s.coolMbps
		}
		if a.ip4 != nil {
			st.IP, st.State = a.ip4.String(), sl.state[Fam4].String()
		}
		if a.ip6 != nil {
			st.IP6, st.State6 = a.ip6.String(), sl.state[Fam6].String()
		}
		out = append(out, st)
	}
	return out
}
