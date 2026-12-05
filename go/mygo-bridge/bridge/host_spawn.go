//go:build cgo

package main

import (
	"encoding/json"
	"errors"
	"sync"

	"github.com/AsukaMujica/mygo-bridge/pkg/bridgecore"
	"github.com/AsukaMujica/mygo-bridge/pkg/music"
	"github.com/AsukaMujica/mygo-bridge/pkg/plugin"
)

type hostSpawnProcess struct {
	handle string
	pid    int

	mu        sync.Mutex
	cachedErr string
	released  bool
}

func (p *hostSpawnProcess) PID() int { return p.pid }

func (p *hostSpawnProcess) Write(text string) error {
	b, err := invokeHost("spawnWrite", map[string]any{"handle": p.handle, "text": text})
	if err != nil {
		return err
	}
	var res struct {
		OK    bool   `json:"ok"`
		Error string `json:"error"`
	}
	if err := json.Unmarshal(b, &res); err != nil {
		return err
	}
	if !res.OK {
		return errors.New(res.Error)
	}
	return nil
}

func (p *hostSpawnProcess) CloseStdin() error {
	b, err := invokeHost("spawnCloseStdin", map[string]any{"handle": p.handle})
	if err != nil {
		return err
	}
	var res struct {
		OK    bool   `json:"ok"`
		Error string `json:"error"`
	}
	if err := json.Unmarshal(b, &res); err != nil {
		return err
	}
	if !res.OK {
		return errors.New(res.Error)
	}
	return nil
}

func (p *hostSpawnProcess) ReadLine() (string, bool) {
	b, err := invokeHost("spawnReadLine", map[string]any{"handle": p.handle})
	if err != nil {
		p.appendErr("spawnReadLine error: " + err.Error())
		return "", false
	}
	var res struct {
		OK    bool   `json:"ok"`
		EOF   bool   `json:"eof"`
		Line  string `json:"line"`
		Error string `json:"error"`
	}
	if err := json.Unmarshal(b, &res); err != nil {
		p.appendErr("spawnReadLine decode error: " + err.Error())
		return "", false
	}
	if !res.OK {
		if res.Error != "" {
			p.appendErr(res.Error)
		}
		return "", false
	}
	if res.EOF {
		return "", false
	}
	return res.Line, true
}

func (p *hostSpawnProcess) Wait() int {
	b, err := invokeHost("spawnWait", map[string]any{"handle": p.handle})
	if err != nil {
		p.appendErr("spawnWait error: " + err.Error())
		return 1
	}
	var res struct {
		OK    bool   `json:"ok"`
		Code  int    `json:"code"`
		Error string `json:"error"`
	}
	if err := json.Unmarshal(b, &res); err != nil || !res.OK {
		if res.Error != "" {
			p.appendErr(res.Error)
		}
		return 1
	}
	return res.Code
}

func (p *hostSpawnProcess) Kill() error {
	_, err := invokeHost("spawnKill", map[string]any{"handle": p.handle})
	return err
}

func (p *hostSpawnProcess) ErrorOutput() string {
	p.mu.Lock()
	if p.released {
		out := p.cachedErr
		p.mu.Unlock()
		return out
	}
	p.mu.Unlock()

	b, err := invokeHost("spawnErrorOutput", map[string]any{"handle": p.handle})
	if err != nil {
		p.mu.Lock()
		out := p.cachedErr
		p.mu.Unlock()
		return out
	}
	var res struct {
		OK   bool   `json:"ok"`
		Text string `json:"text"`
	}
	if err := json.Unmarshal(b, &res); err != nil || !res.OK {
		p.mu.Lock()
		out := p.cachedErr
		p.mu.Unlock()
		return out
	}
	p.mu.Lock()
	if res.Text != "" {
		p.cachedErr = res.Text
	}
	out := p.cachedErr
	p.mu.Unlock()
	return out
}

func (p *hostSpawnProcess) Release() {
	// Snapshot final stderr before freeing host handle so post-exit ErrorOutput() still works.
	_ = p.ErrorOutput()
	p.mu.Lock()
	if p.released {
		p.mu.Unlock()
		return
	}
	p.released = true
	p.mu.Unlock()
	_, _ = invokeHost("spawnRelease", map[string]any{"handle": p.handle})
}

func (p *hostSpawnProcess) appendErr(msg string) {
	p.mu.Lock()
	if p.cachedErr != "" {
		p.cachedErr += "\n"
	}
	p.cachedErr += msg
	p.mu.Unlock()
}

func installBridgeHooksOnce() {
	hooksOnce.Do(func() {
		plugin.SetOpenURL(func(rawURL string) error {
			b, err := invokeHost("openURL", map[string]string{"url": rawURL})
			if err != nil {
				return err
			}
			var res struct {
				OK    bool   `json:"ok"`
				Error string `json:"error"`
			}
			if err := json.Unmarshal(b, &res); err != nil {
				return err
			}
			if !res.OK {
				return errors.New(res.Error)
			}
			return nil
		})

		plugin.SetWebSignIn(func(o plugin.WebSignIn) (string, error) {
			b, err := invokeHost("webSignIn", map[string]any{
				"plugin":    o.Plugin,
				"pluginId":  o.Plugin,
				"name":      o.Name,
				"attemptId": o.AttemptID,
				"url":       o.URL,
				"cookiesOf": o.CookiesOf,
				"until":     o.Until,
				"userAgent": o.UserAgent,
			})
			if err != nil {
				return "", err
			}
			var res struct {
				OK        bool   `json:"ok"`
				Cookie    string `json:"cookie"`
				Cancelled bool   `json:"cancelled"`
				Error     string `json:"error"`
			}
			if err := json.Unmarshal(b, &res); err != nil {
				return "", err
			}
			if !res.OK {
				if res.Cancelled {
					return "", plugin.ErrCancelled
				}
				return "", errors.New(res.Error)
			}
			return res.Cookie, nil
		})

		mgr.SetSignInPromptAttemptHandler(func(pluginID, attemptID string, prompt music.SignInPrompt) {
			_, _ = invokeHost("signInPrompt", map[string]any{
				"pluginId":  pluginID,
				"attemptId": attemptID,
				"qr":        prompt.QR,
				"text":      prompt.Text,
			})
		})

		mgr.SetCancelWebSignInHandler(func(pluginID, attemptID string) {
			_, _ = invokeHost("cancelWebSignIn", map[string]any{
				"pluginId":  pluginID,
				"attemptId": attemptID,
			})
		})

		mgr.SetReloadedHandler(func(pluginID string, snap bridgecore.PluginSnapshot) {
			_, _ = invokeHost("pluginReloaded", map[string]any{
				"pluginId": pluginID,
				"snapshot": snap,
			})
		})

		plugin.SetSpawnHandler(func(pluginID, dir, command string, args []string) (plugin.SpawnProcess, error) {
			b, err := invokeHost("spawnStart", map[string]any{
				"pluginId": pluginID,
				"dir":      dir,
				"command":  command,
				"args":     args,
			})
			if err != nil {
				return nil, err
			}
			var res struct {
				OK     bool   `json:"ok"`
				Handle string `json:"handle"`
				PID    int    `json:"pid"`
				Error  string `json:"error"`
			}
			if err := json.Unmarshal(b, &res); err != nil {
				return nil, err
			}
			if !res.OK {
				return nil, errors.New(res.Error)
			}
			return &hostSpawnProcess{handle: res.Handle, pid: res.PID}, nil
		})
	})
}
