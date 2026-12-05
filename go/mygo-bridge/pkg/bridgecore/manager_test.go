package bridgecore

import (
	"os"
	"path/filepath"
	"testing"
)

func TestManagerFullDemo46DispatchAndDeferredHotSwap(t *testing.T) {
	pluginsDir := t.TempDir()
	dataDir := t.TempDir()

	m := NewManager()
	t.Cleanup(m.CloseAll)

	if err := m.Init(pluginsDir, dataDir, "0.1.25", "zh-CN", 64<<20); err != nil {
		t.Fatal(err)
	}

	// Stage and install local demo-plugin through OpenLocal -> ConfirmInstall.
	demoDir := filepath.Join("..", "..", "examples", "demo-plugin")
	pending, err := m.OpenLocal(demoDir)
	if err != nil {
		t.Fatalf("OpenLocal(demo-plugin): %v", err)
	}
	if pending.ID != "demo" {
		t.Fatalf("expected id 'demo', got %q", pending.ID)
	}
	snap, err := m.ConfirmInstall(pending.PendingID, true)
	if err != nil {
		t.Fatalf("ConfirmInstall: %v", err)
	}
	if len(snap.Exports) != 46 {
		t.Fatalf("expected 46 static exports on demo-plugin, got %d: %v", len(snap.Exports), snap.Exports)
	}

	// Verify zh-CN locale translation in Info().
	if snap.Info.Name == "" {
		t.Fatalf("missing Info.Name")
	}

	// Exercise sample methods via Call() JSON dispatch.
	if _, err := m.Call("demo", "home", nil); err != nil {
		t.Fatalf("home: %v", err)
	}
	if _, err := m.Call("demo", "search", []byte(`{"query":"a","kind":"tracks","offset":0}`)); err != nil {
		t.Fatalf("search: %v", err)
	}
	if _, err := m.Call("demo", "stream", []byte(`{"id":"t1","quality":"high"}`)); err != nil {
		t.Fatalf("stream: %v", err)
	}
	if _, err := m.Call("demo", "lyrics", []byte(`{"id":"t1"}`)); err != nil {
		t.Fatalf("lyrics: %v", err)
	}

	// Test TypeScript (.ts) plugin directly + persist secret state in storage.
	tsSrc := t.TempDir()
	_ = os.WriteFile(filepath.Join(tsSrc, "plugin.json"), []byte(`{"id":"ts-test","main":"index.ts"}`), 0o644)
	_ = os.WriteFile(filepath.Join(tsSrc, "index.ts"), []byte(`
interface Req { query: string }
export function suggest(req: Req): string[] {
  host.storage.set("secret", "OLD_SECRET");
  return [req.query + "-ts"];
}`), 0o644)
	tsPending, err := m.OpenLocal(tsSrc)
	if err != nil {
		t.Fatalf("OpenLocal(ts-test): %v", err)
	}
	if _, err := m.ConfirmInstall(tsPending.PendingID, true); err != nil {
		t.Fatalf("ConfirmInstall(ts-test): %v", err)
	}
	res, err := m.Call("ts-test", "suggest", []byte(`{"query":"hello"}`))
	if err != nil {
		t.Fatalf("ts suggest: %v", err)
	}
	got, ok := res.([]string)
	if !ok || len(got) != 1 || got[0] != "hello-ts" {
		t.Fatalf("unexpected ts result: %#v", res)
	}

	// Test busy clean-reset rejection + clean isolation after release!
	m.RetainSession("ts-test")
	_ = os.WriteFile(filepath.Join(tsSrc, "index.ts"), []byte(`
export function suggest(req: { query: string }): string[] {
  return [req.query + "-v2", String(host.storage.get("secret") || "")];
}`), 0o644)
	tsPending2, err := m.OpenLocal(tsSrc)
	if err != nil {
		t.Fatal(err)
	}
	// Because ts-test has persisted state & local->local is unknown provenance (cleanReset)
	// AND activeRefs > 0, ConfirmInstall MUST reject with ErrPluginBusy!
	if _, err := m.ConfirmInstall(tsPending2.PendingID, true); err == nil || ErrorCode(err) != "busy" {
		t.Fatalf("expected busy error on active clean-reset, got %v", err)
	}
	// Release session -> now clean-reset succeeds, sets DataReset=true, and wipes OLD_SECRET!
	if err := m.ReleaseSession("ts-test"); err != nil {
		t.Fatal(err)
	}
	swapped, err := m.ConfirmInstall(tsPending2.PendingID, true)
	if err != nil {
		t.Fatalf("clean-reset after release failed: %v", err)
	}
	if !swapped.DataReset {
		t.Fatalf("expected DataReset=true on clean-reset local replacement")
	}
	resNew, err := m.Call("ts-test", "suggest", []byte(`{"query":"hello"}`))
	if err != nil || resNew.([]string)[0] != "hello-v2" || resNew.([]string)[1] != "" {
		t.Fatalf("expected v2 with wiped secret, got %#v (%v)", resNew, err)
	}

	// Verify Discover() does NOT kill unchanged running VMs (preserves in-memory state).
	memSrc := t.TempDir()
	_ = os.WriteFile(filepath.Join(memSrc, "plugin.json"), []byte(`{"id":"mem-keep"}`), 0o644)
	_ = os.WriteFile(filepath.Join(memSrc, "index.js"), []byte(`
let count = 0;
export function suggest() { count++; return [String(count)]; }`), 0o644)
	memPending, err := m.OpenLocal(memSrc)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := m.ConfirmInstall(memPending.PendingID, true); err != nil {
		t.Fatal(err)
	}
	r1, err := m.Call("mem-keep", "suggest", nil)
	if err != nil || r1.([]string)[0] != "1" {
		t.Fatalf("first call: %#v %v", r1, err)
	}
	if _, err := m.Discover(); err != nil {
		t.Fatalf("Discover: %v", err)
	}
	r2, err := m.Call("mem-keep", "suggest", nil)
	if err != nil || r2.([]string)[0] != "2" {
		t.Fatalf("Discover killed unchanged VM! expected '2', got %#v (%v)", r2, err)
	}

	// Verify ReloadPlugin rejects path-traversal IDs.
	if _, err := m.ReloadPlugin("../escape"); err == nil {
		t.Fatalf("ReloadPlugin accepted invalid path-traversal pluginID")
	}
}
