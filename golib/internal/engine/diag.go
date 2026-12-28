package engine

import (
	"encoding/json"
	"sync"
	"time"
)

// DiagEvent is a lightweight diagnostic log entry surfaced to the Android UI.
type DiagEvent struct {
	Level     string `json:"level"`
	Tag       string `json:"tag"`
	Message   string `json:"message"`
	Timestamp int64  `json:"timestamp"`
}

const maxDiagEvents = 120

var (
	diagMu     sync.Mutex
	diagEvents []DiagEvent
)

// RecordEvent appends a diagnostic log entry to the bounded in-memory ring buffer.
func RecordEvent(level, tag, message string) {
	ev := DiagEvent{
		Level:     level,
		Tag:       tag,
		Message:   message,
		Timestamp: time.Now().UnixMilli(),
	}
	diagMu.Lock()
	if len(diagEvents) >= maxDiagEvents {
		copy(diagEvents, diagEvents[1:])
		diagEvents[len(diagEvents)-1] = ev
	} else {
		diagEvents = append(diagEvents, ev)
	}
	diagMu.Unlock()
}

// DrainDiagEventsJSON returns buffered diagnostic events as JSON and clears the buffer.
func DrainDiagEventsJSON() string {
	diagMu.Lock()
	if len(diagEvents) == 0 {
		diagMu.Unlock()
		return "[]"
	}
	batch := diagEvents
	diagEvents = nil
	diagMu.Unlock()
	b, _ := json.Marshal(batch)
	return string(b)
}
