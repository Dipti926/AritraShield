package engine

import "context"

// Which kinds of link a flow may use. The per-app firewall restricts an app to one of them.
const (
	LinkWifi   = 1 << iota // Wi-Fi, Ethernet and anything else that is not mobile data
	LinkMobile             // mobile data
	LinkAny    = LinkWifi | LinkMobile
)

type linksKey struct{}

// WithLinks limits the dials made with the returned context to the given kinds of link.
func WithLinks(ctx context.Context, links int) context.Context {
	if links == LinkAny {
		return ctx
	}
	return context.WithValue(ctx, linksKey{}, links)
}

func linksFrom(ctx context.Context) int {
	if v, ok := ctx.Value(linksKey{}).(int); ok {
		return v
	}
	return LinkAny
}

// excluded is the starting skip set of a dial: every slot of a kind the flow may not use.
func (s *Scheduler) excluded(links int) map[string]struct{} {
	skip := map[string]struct{}{}
	if links == LinkAny {
		return skip
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, sl := range s.slots {
		kind := LinkWifi
		if sl.phone.Load() {
			kind = LinkMobile
		}
		if links&kind == 0 {
			skip[sl.key] = struct{}{}
		}
	}
	return skip
}
