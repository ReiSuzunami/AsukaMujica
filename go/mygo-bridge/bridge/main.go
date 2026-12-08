package main

/*
#include <stdlib.h>
#include <stdint.h>

typedef char* (*mygo_host_callback_fn)(const char* op, const char* payload_json, uintptr_t user_data);
typedef void (*mygo_host_free_fn)(char* ptr);

static char* invoke_host_cb(mygo_host_callback_fn fn, const char* op, const char* payload, uintptr_t user_data) {
    if (fn == NULL) {
        return NULL;
    }
    return fn(op, payload, user_data);
}

static void invoke_host_free(mygo_host_free_fn fn, char* ptr) {
    if (ptr == NULL) {
        return;
    }
    if (fn != NULL) {
        fn(ptr);
    } else {
        free(ptr);
    }
}
*/
import "C"

import (
	"encoding/json"
	"errors"
	"fmt"
	"sync"
	"unsafe"

	"github.com/AsukaMujica/mygo-bridge/pkg/bridgecore"
	"github.com/AsukaMujica/mygo-bridge/pkg/i18n"
	"github.com/AsukaMujica/mygo-bridge/pkg/lt"
	"github.com/AsukaMujica/mygo-bridge/pkg/plugin"
)

var (
	mgr   = bridgecore.NewManager()
	ltMgr = lt.NewManager()

	// Process-level static callback contract: registered once on JNI load and
	// kept alive for process lifetime so in-flight host callbacks can never UAF.
	cbMu      sync.RWMutex
	hostCB    C.mygo_host_callback_fn
	hostFree  C.mygo_host_free_fn
	hostUser  C.uintptr_t
	hooksOnce sync.Once
)

func invokeHost(op string, payload any) ([]byte, error) {
	cbMu.RLock()
	fn, freeFn, ud := hostCB, hostFree, hostUser
	cbMu.RUnlock()

	if fn == nil {
		return nil, errors.New("host callback not registered")
	}

	raw, err := json.Marshal(payload)
	if err != nil {
		return nil, err
	}
	cOp := C.CString(op)
	cPayload := C.CString(string(raw))
	defer C.free(unsafe.Pointer(cOp))
	defer C.free(unsafe.Pointer(cPayload))

	cResp := C.invoke_host_cb(fn, cOp, cPayload, ud)
	if cResp == nil {
		return nil, errors.New("host callback returned null")
	}
	resp := C.GoString(cResp)
	C.invoke_host_free(freeFn, cResp)
	return []byte(resp), nil
}

func cJSON(data any, err error) *C.char {
	return C.CString(bridgecore.MarshalResult(data, err))
}

func recoverCJSON(ret **C.char) {
	if r := recover(); r != nil {
		*ret = cJSON(nil, fmt.Errorf("panic in mygo-bridge: %v", r))
	}
}

func recoverVoid() {
	_ = recover()
}

//export mygo_free_string
func mygo_free_string(ptr *C.char) {
	if ptr != nil {
		C.free(unsafe.Pointer(ptr))
	}
}

//export mygo_set_host_callback
func mygo_set_host_callback(fn C.mygo_host_callback_fn, freeFn C.mygo_host_free_fn, userData C.uintptr_t) {
	defer recoverVoid()
	if fn == nil {
		return // Process-level static callback is never cleared out from under live goroutines.
	}
	cbMu.Lock()
	hostCB = fn
	hostFree = freeFn
	hostUser = userData
	cbMu.Unlock()
	ltMgr.SetEventCallback(func(payload map[string]any) {
		_, _ = invokeHost("lt.event", payload)
	})
	installBridgeHooksOnce()
}

//export mygo_init
func mygo_init(pluginsDir, dataDir, appVersion, lang *C.char, memoryLimitBytes C.int64_t) (ret *C.char) {
	defer recoverCJSON(&ret)
	err := mgr.Init(
		C.GoString(pluginsDir),
		C.GoString(dataDir),
		C.GoString(appVersion),
		C.GoString(lang),
		int64(memoryLimitBytes),
	)
	return cJSON(map[string]any{"initialized": err == nil}, err)
}

//export mygo_set_language
func mygo_set_language(lang *C.char) (ret *C.char) {
	defer recoverCJSON(&ret)
	i18n.SetLanguage(C.GoString(lang))
	return cJSON(map[string]string{"language": i18n.Language()}, nil)
}

//export mygo_set_http_proxy
func mygo_set_http_proxy(proxyURL *C.char) (ret *C.char) {
	defer recoverCJSON(&ret)
	err := plugin.SetHTTPProxy(C.GoString(proxyURL))
	return cJSON(nil, err)
}

//export mygo_set_github_token
func mygo_set_github_token(token *C.char) (ret *C.char) {
	defer recoverCJSON(&ret)
	plugin.SetGitHubToken(C.GoString(token))
	return cJSON(nil, nil)
}

//export mygo_set_github_mirror
func mygo_set_github_mirror(mirrorURL *C.char) (ret *C.char) {
	defer recoverCJSON(&ret)
	normalized, err := plugin.SetGitHubMirror(C.GoString(mirrorURL))
	if err != nil {
		return cJSON(nil, err)
	}
	return cJSON(map[string]string{"mirror": normalized}, nil)
}

//export mygo_discover
func mygo_discover() (ret *C.char) {
	defer recoverCJSON(&ret)
	list, err := mgr.Discover()
	return cJSON(list, err)
}

//export mygo_list_plugins
func mygo_list_plugins() (ret *C.char) {
	defer recoverCJSON(&ret)
	return cJSON(mgr.ListPlugins(), nil)
}

//export mygo_call
func mygo_call(pluginID, method, paramsJSON *C.char) (ret *C.char) {
	defer recoverCJSON(&ret)
	var raw []byte
	if paramsJSON != nil {
		raw = []byte(C.GoString(paramsJSON))
	}
	res, err := mgr.Call(C.GoString(pluginID), C.GoString(method), raw)
	return cJSON(res, err)
}

//export mygo_lt_call
func mygo_lt_call(method, paramsJSON *C.char) (ret *C.char) {
	defer recoverCJSON(&ret)
	var raw []byte
	if paramsJSON != nil {
		raw = []byte(C.GoString(paramsJSON))
	}
	res, err := ltMgr.Call(C.GoString(method), raw)
	return cJSON(res, err)
}

//export mygo_headers_for
func mygo_headers_for(pluginID, rawURL, kind *C.char) (ret *C.char) {
	defer recoverCJSON(&ret)
	hdrs, err := mgr.HeadersFor(C.GoString(pluginID), C.GoString(rawURL), C.GoString(kind))
	return cJSON(hdrs, err)
}

//export mygo_get_setting
func mygo_get_setting(pluginID, key *C.char) (ret *C.char) {
	defer recoverCJSON(&ret)
	val, err := mgr.GetSetting(C.GoString(pluginID), C.GoString(key))
	return cJSON(map[string]string{"value": val}, err)
}

//export mygo_set_setting
func mygo_set_setting(pluginID, key, value *C.char) (ret *C.char) {
	defer recoverCJSON(&ret)
	res, err := mgr.SetSetting(C.GoString(pluginID), C.GoString(key), C.GoString(value))
	return cJSON(res, err)
}

//export mygo_grant_process
func mygo_grant_process(pluginID *C.char, granted C.int) (ret *C.char) {
	defer recoverCJSON(&ret)
	err := mgr.GrantProcess(C.GoString(pluginID), granted != 0)
	return cJSON(nil, err)
}

//export mygo_retain_session
func mygo_retain_session(pluginID *C.char) {
	defer recoverVoid()
	mgr.RetainSession(C.GoString(pluginID))
}

//export mygo_release_session
func mygo_release_session(pluginID *C.char) (ret *C.char) {
	defer recoverCJSON(&ret)
	err := mgr.ReleaseSession(C.GoString(pluginID))
	return cJSON(nil, err)
}

//export mygo_reload_plugin
func mygo_reload_plugin(pluginID *C.char) (ret *C.char) {
	defer recoverCJSON(&ret)
	snap, err := mgr.ReloadPlugin(C.GoString(pluginID))
	return cJSON(snap, err)
}

//export mygo_close_plugin
func mygo_close_plugin(pluginID *C.char) {
	defer recoverVoid()
	mgr.ClosePlugin(C.GoString(pluginID))
}

//export mygo_close_all
func mygo_close_all() {
	defer recoverVoid()
	mgr.CloseAll()
}

//export mygo_trim_memory
func mygo_trim_memory(aggressive C.int) (ret *C.char) {
	defer recoverCJSON(&ret)
	res := mgr.TrimMemory(aggressive != 0)
	return cJSON(res, nil)
}

//export mygo_flush_connections
func mygo_flush_connections() {
	defer recoverVoid()
	plugin.FlushIdleConnections()
}

//export mygo_remove_plugin
func mygo_remove_plugin(pluginID *C.char) (ret *C.char) {
	defer recoverCJSON(&ret)
	err := mgr.RemovePlugin(C.GoString(pluginID))
	return cJSON(nil, err)
}

//export mygo_community_search
func mygo_community_search(query *C.char, page C.int) (ret *C.char) {
	defer recoverCJSON(&ret)
	res, err := mgr.Community(C.GoString(query), int(page))
	return cJSON(res, err)
}

//export mygo_community_refresh
func mygo_community_refresh(query *C.char, page C.int) (ret *C.char) {
	defer recoverCJSON(&ret)
	res, err := mgr.RefreshCommunity(C.GoString(query), int(page))
	return cJSON(res, err)
}

//export mygo_check_update
func mygo_check_update(pluginID *C.char) (ret *C.char) {
	defer recoverCJSON(&ret)
	res, err := mgr.CheckUpdate(C.GoString(pluginID))
	return cJSON(res, err)
}

//export mygo_fetch_repo
func mygo_fetch_repo(repo *C.char) (ret *C.char) {
	defer recoverCJSON(&ret)
	res, err := mgr.FetchRepo(C.GoString(repo))
	return cJSON(res, err)
}

//export mygo_open_local
func mygo_open_local(path *C.char) (ret *C.char) {
	defer recoverCJSON(&ret)
	res, err := mgr.OpenLocal(C.GoString(path))
	return cJSON(res, err)
}

//export mygo_sign_in
func mygo_sign_in(pluginID, attemptID *C.char) (ret *C.char) {
	defer recoverCJSON(&ret)
	res, err := mgr.SignIn(C.GoString(pluginID), C.GoString(attemptID))
	return cJSON(res, err)
}

//export mygo_cancel_sign_in
func mygo_cancel_sign_in(pluginID, attemptID *C.char) (ret *C.char) {
	defer recoverCJSON(&ret)
	ok := mgr.CancelSignIn(C.GoString(pluginID), C.GoString(attemptID))
	return cJSON(map[string]bool{"cancelled": ok}, nil)
}

//export mygo_confirm_install
func mygo_confirm_install(pendingID *C.char, cleanReset C.int) (ret *C.char) {
	defer recoverCJSON(&ret)
	snap, err := mgr.ConfirmInstall(C.GoString(pendingID), cleanReset != 0)
	return cJSON(snap, err)
}

//export mygo_confirm_install_mode
func mygo_confirm_install_mode(pendingID *C.char, dataMode C.int) (ret *C.char) {
	defer recoverCJSON(&ret)
	var mode plugin.InstallDataMode
	switch int(dataMode) {
	case 1:
		mode = plugin.DataModeCleanReset
	case 2:
		mode = plugin.DataModeKeepLocal
	default:
		mode = plugin.DataModeDefault
	}
	snap, err := mgr.ConfirmInstallWithMode(C.GoString(pendingID), mode)
	return cJSON(snap, err)
}

//export mygo_discard_pending
func mygo_discard_pending(pendingID *C.char) {
	defer recoverVoid()
	mgr.DiscardPending(C.GoString(pendingID))
}

func main() {}
