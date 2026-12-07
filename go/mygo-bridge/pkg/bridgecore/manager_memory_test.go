package bridgecore

import (
	"errors"
	"os"
	"path/filepath"
	"slices"
	"sync"
	"testing"
	"time"

	"github.com/AsukaMujica/mygo-bridge/pkg/plugin"
)

func writeTrimTestPlugin(t *testing.T, pluginsDir, id string) {
	t.Helper()
	dir := filepath.Join(pluginsDir, id)
	if err := os.MkdirAll(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	manifest := `{"id":"` + id + `","name":"` + id + `","version":"1.0.0"}`
	script := `export async function search({ query }) {
		return { tracks: [{ id: "` + id + `-1", name: String(query || "") }], more: false };
	}`
	if err := os.WriteFile(filepath.Join(dir, "plugin.json"), []byte(manifest), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "index.js"), []byte(script), 0o644); err != nil {
		t.Fatal(err)
	}
}

func TestTrimMemoryRespectsIdleThresholdPreservesPlayingAndRestartsCleanly(t *testing.T) {
	tmp := t.TempDir()
	pluginsDir := filepath.Join(tmp, "plugins")
	dataDir := filepath.Join(tmp, "data")
	writeTrimTestPlugin(t, pluginsDir, "idle-a")
	writeTrimTestPlugin(t, pluginsDir, "playing-b")

	mgr := NewManager()
	mgr.idleEvictAfter = 2 * time.Minute
	defer mgr.CloseAll()
	if err := mgr.Init(pluginsDir, dataDir, "0.1.26", "en", 32<<20); err != nil {
		t.Fatal(err)
	}
	if _, err := mgr.Discover(); err != nil {
		t.Fatal(err)
	}

	// Warm both VMs via Call.
	if _, err := mgr.Call("idle-a", "search", []byte(`{"query":"lemon","kind":"tracks","offset":0}`)); err != nil {
		t.Fatalf("idle-a initial call: %v", err)
	}
	if _, err := mgr.Call("playing-b", "search", []byte(`{"query":"lemon","kind":"tracks","offset":0}`)); err != nil {
		t.Fatalf("playing-b initial call: %v", err)
	}
	mgr.RetainSession("playing-b")

	// Freshly used VM is NOT evicted on non-aggressive UI_HIDDEN trim (quick task switch).
	freshRes := mgr.TrimMemory(false)
	if len(freshRes.ClosedPlugins) != 0 || freshRes.WarmAfter != 2 {
		t.Fatalf("expected freshly used VM to stay warm on UI_HIDDEN, got %+v", freshRes)
	}

	// Age idle-a past idleEvictAfter: UI_HIDDEN closes only idle-a, preserving playing-b.
	mgr.mu.Lock()
	mgr.lastUsed["idle-a"] = time.Now().Add(-3 * time.Minute).UnixNano()
	mgr.mu.Unlock()
	res := mgr.TrimMemory(false)
	if !slices.Equal(res.ClosedPlugins, []string{"idle-a"}) {
		t.Fatalf("ClosedPlugins = %v, want [idle-a]", res.ClosedPlugins)
	}
	if !res.FreedOS || res.WarmBefore != 2 || res.WarmAfter != 1 {
		t.Fatalf("unexpected trim summary: %+v", res)
	}

	// Second immediate trim with nothing idle is throttled and does not storm GC.
	res2 := mgr.TrimMemory(true)
	if len(res2.ClosedPlugins) != 0 || res2.FreedOS {
		t.Fatalf("expected throttled no-op on immediate second trim, got %+v", res2)
	}

	// Closed plugin restarts cleanly on next Call without recompiling or erroring.
	if _, err := mgr.Call("idle-a", "search", []byte(`{"query":"after","kind":"tracks","offset":0}`)); err != nil {
		t.Fatalf("idle-a restart call failed: %v", err)
	}
	stats := mgr.MemoryStats()
	if !slices.Equal(stats.WarmPlugins, []string{"idle-a", "playing-b"}) {
		t.Fatalf("WarmPlugins after restart = %v", stats.WarmPlugins)
	}
	if !slices.Equal(stats.ActivePlugins, []string{"playing-b"}) {
		t.Fatalf("ActivePlugins = %v", stats.ActivePlugins)
	}

	// Releasing playback + aggressive trim (BACKGROUND/low-memory) closes both immediately regardless of age.
	if err := mgr.ReleaseSession("playing-b"); err != nil {
		t.Fatal(err)
	}
	res3 := mgr.TrimMemory(true)
	if !slices.Equal(res3.ClosedPlugins, []string{"idle-a", "playing-b"}) || res3.WarmAfter != 0 {
		t.Fatalf("expected both closed on aggressive trim after ReleaseSession, got %+v", res3)
	}
}

func TestTrimMemoryRacesCleanlyWithConcurrentCalls(t *testing.T) {
	tmp := t.TempDir()
	pluginsDir := filepath.Join(tmp, "plugins")
	dataDir := filepath.Join(tmp, "data")
	writeTrimTestPlugin(t, pluginsDir, "racy")

	mgr := NewManager()
	defer mgr.CloseAll()
	if err := mgr.Init(pluginsDir, dataDir, "0.1.26", "en", 32<<20); err != nil {
		t.Fatal(err)
	}
	if _, err := mgr.Discover(); err != nil {
		t.Fatal(err)
	}

	var wg sync.WaitGroup
	errCh := make(chan error, 64)
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for j := 0; j < 6; j++ {
				if _, err := mgr.Call("racy", "search", []byte(`{"query":"q","kind":"tracks","offset":0}`)); err != nil {
					errCh <- err
					return
				}
			}
		}()
	}
	for i := 0; i < 4; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for j := 0; j < 5; j++ {
				mgr.TrimMemory(true)
			}
		}()
	}
	wg.Wait()
	close(errCh)
	for err := range errCh {
		t.Fatalf("concurrent Call failed during TrimMemory: %v", err)
	}
}

func TestTrimMemoryRacesCleanlyWithReloadAndSignInCancel(t *testing.T) {
	tmp := t.TempDir()
	pluginsDir := filepath.Join(tmp, "plugins")
	dataDir := filepath.Join(tmp, "data")
	writeTrimTestPlugin(t, pluginsDir, "racy")

	mgr := NewManager()
	defer mgr.CloseAll()
	if err := mgr.Init(pluginsDir, dataDir, "0.1.26", "en", 32<<20); err != nil {
		t.Fatal(err)
	}
	if _, err := mgr.Discover(); err != nil {
		t.Fatal(err)
	}

	var wg sync.WaitGroup
	errCh := make(chan error, 128)
	for i := 0; i < 6; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for j := 0; j < 6; j++ {
				if _, err := mgr.Call("racy", "search", []byte(`{"query":"q","kind":"tracks","offset":0}`)); err != nil {
					// Back-to-back ReloadPlugin may legitimately retire twice in a row (Call retries once).
					if !errors.Is(err, plugin.ErrRetired) && !errors.Is(err, plugin.ErrNotDispatched) {
						errCh <- err
						return
					}
				}
			}
		}()
	}
	for i := 0; i < 3; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for j := 0; j < 5; j++ {
				mgr.TrimMemory(true)
			}
		}()
	}
	wg.Add(1)
	go func() {
		defer wg.Done()
		for j := 0; j < 3; j++ {
			_, _ = mgr.ReloadPlugin("racy")
		}
	}()
	wg.Add(1)
	go func() {
		defer wg.Done()
		for j := 0; j < 3; j++ {
			mgr.CancelSignIn("racy", "att-race")
		}
	}()
	wg.Wait()
	close(errCh)
	for err := range errCh {
		t.Fatalf("unexpected error during TrimMemory/ReloadPlugin/CancelSignIn: %v", err)
	}
}
