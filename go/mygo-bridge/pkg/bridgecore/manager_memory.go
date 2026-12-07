package bridgecore

import (
	"fmt"
	"runtime"
	"runtime/debug"
	"slices"
	"time"

	"github.com/AsukaMujica/mygo-bridge/pkg/plugin"
)

const (
	defaultTrimThrottle   = 30 * time.Second
	defaultIdleEvictAfter = 2 * time.Minute
)

// TrimMemoryResult summarizes what TrimMemory reclaimed for diagnostics and tests.
type TrimMemoryResult struct {
	ClosedPlugins []string `json:"closedPlugins"`
	WarmBefore    int      `json:"warmBefore"`
	WarmAfter     int      `json:"warmAfter"`
	FreedOS       bool     `json:"freedOs"`
	HeapAlloc     uint64   `json:"heapAlloc"`
	HeapSys       uint64   `json:"heapSys"`
	HeapIdle      uint64   `json:"heapIdle"`
	HeapReleased  uint64   `json:"heapReleased"`
}

// MemoryStatsResult reports live VM counts and Go runtime memory metrics.
type MemoryStatsResult struct {
	WarmPlugins   []string `json:"warmPlugins"`
	ActivePlugins []string `json:"activePlugins"`
	HeapAlloc     uint64   `json:"heapAlloc"`
	HeapSys       uint64   `json:"heapSys"`
	HeapIdle      uint64   `json:"heapIdle"`
	HeapReleased  uint64   `json:"heapReleased"`
	NumGoroutine  int      `json:"numGoroutine"`
}

// acquirePlugin waits for any in-flight reload or background VM close to finish,
// atomically records an in-flight JS call under m.mu, and marks the plugin VM warm.
// Callers MUST invoke the returned release function when the JS call completes.
func (m *Manager) acquirePlugin(id string) (*plugin.Plugin, func(), error) {
	for {
		m.mu.Lock()
		p := m.plugins[id]
		reloadCh := m.reloading[id]
		if p == nil {
			m.mu.Unlock()
			if reloadCh != nil {
				<-reloadCh
				continue
			}
			return nil, nil, fmt.Errorf("%w: %s", ErrNotFound, id)
		}
		if closeCh := m.closing[id]; closeCh != nil {
			m.mu.Unlock()
			<-closeCh
			continue
		}
		m.inFlight[id]++
		m.vmWarm[id] = true
		m.lastUsed[id] = time.Now().UnixNano()
		m.mu.Unlock()

		released := false
		release := func() {
			m.mu.Lock()
			if !released {
				released = true
				m.lastUsed[id] = time.Now().UnixNano()
				if m.inFlight[id] > 0 {
					m.inFlight[id]--
					if m.inFlight[id] == 0 {
						delete(m.inFlight, id)
					}
				}
			}
			m.mu.Unlock()
		}
		return p, release, nil
	}
}

// TrimMemory closes idle plugin JS VMs (playbackRefs == 0, no active sign-in,
// zero in-flight calls, not reloading) without retiring their compiled modules.
// Non-aggressive trims (UI_HIDDEN) only close VMs idle for at least 2 minutes so
// quick task switches never pay a cold JS restart; aggressive trims (BACKGROUND /
// low memory) close all idle VMs immediately. Runs runtime.GC + debug.FreeOSMemory()
// when VMs were closed or when aggressive is true and the throttle window elapsed.
func (m *Manager) TrimMemory(aggressive bool) TrimMemoryResult {
	idleAfter := m.idleEvictAfter
	if idleAfter <= 0 {
		idleAfter = defaultIdleEvictAfter
	}
	if aggressive {
		idleAfter = 0
	}
	return m.trimMemoryWithIdle(aggressive, idleAfter)
}

func (m *Manager) trimMemoryWithIdle(aggressive bool, idleAfter time.Duration) TrimMemoryResult {
	type closeTarget struct {
		id string
		p  *plugin.Plugin
		ch chan struct{}
	}

	now := time.Now().UnixNano()
	m.mu.Lock()
	warmBefore := len(m.vmWarm)
	var targets []closeTarget
	for id := range m.vmWarm {
		p := m.plugins[id]
		if p == nil {
			delete(m.vmWarm, id)
			delete(m.lastUsed, id)
			continue
		}
		if m.isActiveLocked(id) || m.inFlight[id] > 0 || m.reloading[id] != nil || m.closing[id] != nil {
			continue
		}
		if idleAfter > 0 {
			if last := m.lastUsed[id]; last > 0 && time.Duration(now-last) < idleAfter {
				continue
			}
		}
		ch := make(chan struct{})
		m.closing[id] = ch
		targets = append(targets, closeTarget{id: id, p: p, ch: ch})
	}
	m.mu.Unlock()

	closedIDs := make([]string, 0, len(targets))
	for _, t := range targets {
		t.p.Close()
		m.mu.Lock()
		if m.closing[t.id] == t.ch {
			delete(m.closing, t.id)
		}
		// Only clear warm state if ReloadPlugin has not replaced this plugin instance meanwhile.
		if m.plugins[t.id] == t.p {
			delete(m.vmWarm, t.id)
			delete(m.lastUsed, t.id)
		}
		m.mu.Unlock()
		close(t.ch)
		closedIDs = append(closedIDs, t.id)
	}
	slices.Sort(closedIDs)

	freedOS := false
	now = time.Now().UnixNano()
	prev := m.lastTrimNano.Load()
	throttleElapsed := prev == 0 || time.Duration(now-prev) >= defaultTrimThrottle
	if len(closedIDs) > 0 || (aggressive && throttleElapsed) {
		if m.lastTrimNano.CompareAndSwap(prev, now) || len(closedIDs) > 0 {
			m.lastTrimNano.Store(now)
			runtime.GC()
			debug.FreeOSMemory()
			freedOS = true
		}
	}

	var ms runtime.MemStats
	runtime.ReadMemStats(&ms)
	m.mu.RLock()
	warmAfter := len(m.vmWarm)
	m.mu.RUnlock()

	return TrimMemoryResult{
		ClosedPlugins: closedIDs,
		WarmBefore:    warmBefore,
		WarmAfter:     warmAfter,
		FreedOS:       freedOS,
		HeapAlloc:     ms.HeapAlloc,
		HeapSys:       ms.HeapSys,
		HeapIdle:      ms.HeapIdle,
		HeapReleased:  ms.HeapReleased,
	}
}

// MemoryStats returns currently warm/active plugins and Go runtime memory counters.
func (m *Manager) MemoryStats() MemoryStatsResult {
	var ms runtime.MemStats
	runtime.ReadMemStats(&ms)
	m.mu.RLock()
	warm := make([]string, 0, len(m.vmWarm))
	for id := range m.vmWarm {
		warm = append(warm, id)
	}
	active := make([]string, 0)
	for id := range m.plugins {
		if m.isActiveLocked(id) {
			active = append(active, id)
		}
	}
	m.mu.RUnlock()
	slices.Sort(warm)
	slices.Sort(active)
	return MemoryStatsResult{
		WarmPlugins:   warm,
		ActivePlugins: active,
		HeapAlloc:     ms.HeapAlloc,
		HeapSys:       ms.HeapSys,
		HeapIdle:      ms.HeapIdle,
		HeapReleased:  ms.HeapReleased,
		NumGoroutine:  runtime.NumGoroutine(),
	}
}
