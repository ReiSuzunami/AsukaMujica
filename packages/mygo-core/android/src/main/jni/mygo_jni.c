/*
 * libmygojni.so — the thin JNI shim between mygo_core.runtime.NativeBridge
 * (Kotlin) and libmygoplugin.so (the Go c-shared moejs plugin engine).
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * Design notes:
 *  - libmygoplugin.so is loaded with dlopen + dlsym rather than linked, on
 *    every ABI (arm64-v8a, armeabi-v7a, x86_64). Where it is missing or lacks a
 *    symbol, every call answers a Go style envelope {"ok":false,...} instead of
 *    crashing.
 *  - Every JNI allocation and copy is checked: a failed input copy never
 *    reaches Go, a failed output never leaves a pending exception behind an
 *    error envelope, and no size_t is narrowed to jsize unchecked.
 *  - Strings cross JNI as byte[] holding standard UTF-8, never as jstring:
 *    GetStringUTFChars/NewStringUTF speak *modified* UTF-8, which encodes
 *    supplementary characters (emoji in track titles, search queries) as
 *    surrogate pairs that Go would reject as invalid UTF-8 (and CheckJNI would
 *    abort on in the other direction). Kotlin does the UTF-8 encoding.
 *  - Every char* the engine returns is copied into a Java byte[] and then
 *    always released with mygo_free_string.
 *  - Go calls the host back (spawn*, webSignIn, cancelWebSignIn, openURL,
 *    signInPrompt, pluginReloaded) from
 *    arbitrary goroutine threads: the trampoline attaches such a thread for the
 *    duration of the call only, runs inside its own JNI local frame (so a
 *    long-lived Go thread never grows the local reference table), clears any
 *    Java exception into an error envelope, and hands Go a malloc'd copy that
 *    Go frees through host_free.
 */
#include <jni.h>
#include <dlfcn.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <android/log.h>

/*
 * The engine's callback types, as libmygoplugin.h declares them. The cgo
 * header itself asserts a 64-bit GoInt, so it can only be included on LP64
 * ABIs, where C11's identical-typedef redefinition rule makes it a compile-time
 * check that these stay in sync with the Go side. Every exported signature uses
 * only fixed C types (char *, int, int64_t, uintptr_t), never GoInt, so the
 * same declarations hold on ILP32 (armeabi-v7a).
 */
typedef char *(*mygo_host_callback_fn)(const char *op, const char *payload_json, uintptr_t user_data);
typedef void (*mygo_host_free_fn)(char *ptr);
#if defined(__LP64__)
/* cgo's generated preamble defines static helpers this shim never calls. */
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wunused-function"
#include "libmygoplugin.h"
#pragma clang diagnostic pop
#endif

#define LOG_TAG "mygojni"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#define BRIDGE_CLASS "mygo_core/runtime/NativeBridge"

/* ---- engine symbols (dlsym) -------------------------------------------- */

typedef void (*fn_free_string_t)(char *);
typedef void (*fn_set_host_callback_t)(mygo_host_callback_fn, mygo_host_free_fn, uintptr_t);
typedef char *(*fn_init_t)(char *, char *, char *, char *, int64_t);
typedef char *(*fn_s0_t)(void);
typedef char *(*fn_s1_t)(char *);
typedef char *(*fn_s2_t)(char *, char *);
typedef char *(*fn_s3_t)(char *, char *, char *);
typedef char *(*fn_si_t)(char *, int);
typedef char *(*fn_i_t)(int);
typedef void (*fn_v0_t)(void);
typedef void (*fn_v1_t)(char *);

static struct {
    void *handle;
    fn_free_string_t free_string;
    fn_set_host_callback_t set_host_callback;
    fn_init_t init;
    fn_s1_t set_language;
    fn_s1_t set_http_proxy;
    fn_s1_t set_github_token;
    fn_s1_t set_github_mirror;
    fn_s0_t discover;
    fn_s0_t list_plugins;
    fn_s3_t call;
    fn_s2_t lt_call;
    fn_s3_t headers_for;
    fn_s2_t get_setting;
    fn_s3_t set_setting;
    fn_si_t grant_process;
    fn_v1_t retain_session;
    fn_s1_t release_session;
    fn_s1_t reload_plugin;
    fn_v1_t close_plugin;
    fn_v0_t close_all;
    fn_i_t trim_memory;
    fn_v0_t flush_connections;
    fn_s1_t remove_plugin;
    fn_si_t community_search;
    fn_si_t community_refresh;
    fn_s1_t check_update;
    fn_s1_t fetch_repo;
    fn_s1_t open_local;
    fn_s2_t sign_in;
    fn_s2_t cancel_sign_in;
    fn_si_t confirm_install;
    fn_si_t confirm_install_mode;
    fn_v1_t discard_pending;
} E;

#if defined(__LP64__)
/* Each dlsym'd pointer type must match the engine's declaration exactly. */
#define SAME_TYPE(ptr_t, fn) \
    _Static_assert(__builtin_types_compatible_p(ptr_t, __typeof__(&fn)), #fn " changed in libmygoplugin.h")
SAME_TYPE(fn_free_string_t, mygo_free_string);
SAME_TYPE(fn_set_host_callback_t, mygo_set_host_callback);
SAME_TYPE(fn_init_t, mygo_init);
SAME_TYPE(fn_s1_t, mygo_set_language);
SAME_TYPE(fn_s1_t, mygo_set_http_proxy);
SAME_TYPE(fn_s1_t, mygo_set_github_token);
SAME_TYPE(fn_s1_t, mygo_set_github_mirror);
SAME_TYPE(fn_s0_t, mygo_discover);
SAME_TYPE(fn_s0_t, mygo_list_plugins);
SAME_TYPE(fn_s3_t, mygo_call);
SAME_TYPE(fn_s2_t, mygo_lt_call);
SAME_TYPE(fn_s3_t, mygo_headers_for);
SAME_TYPE(fn_s2_t, mygo_get_setting);
SAME_TYPE(fn_s3_t, mygo_set_setting);
SAME_TYPE(fn_si_t, mygo_grant_process);
SAME_TYPE(fn_v1_t, mygo_retain_session);
SAME_TYPE(fn_s1_t, mygo_release_session);
SAME_TYPE(fn_s1_t, mygo_reload_plugin);
SAME_TYPE(fn_v1_t, mygo_close_plugin);
SAME_TYPE(fn_v0_t, mygo_close_all);
SAME_TYPE(fn_i_t, mygo_trim_memory);
SAME_TYPE(fn_v0_t, mygo_flush_connections);
SAME_TYPE(fn_s1_t, mygo_remove_plugin);
SAME_TYPE(fn_si_t, mygo_community_search);
SAME_TYPE(fn_si_t, mygo_community_refresh);
SAME_TYPE(fn_s1_t, mygo_check_update);
SAME_TYPE(fn_s1_t, mygo_fetch_repo);
SAME_TYPE(fn_s1_t, mygo_open_local);
SAME_TYPE(fn_s2_t, mygo_sign_in);
SAME_TYPE(fn_s2_t, mygo_cancel_sign_in);
SAME_TYPE(fn_si_t, mygo_confirm_install);
SAME_TYPE(fn_si_t, mygo_confirm_install_mode);
SAME_TYPE(fn_v1_t, mygo_discard_pending);
#undef SAME_TYPE
#endif

/* Set once in JNI_OnLoad (under the class loader's lock), read-only after. */
static int g_engine_ok = 0;
static char g_engine_error[768] = "{\"ok\":false,\"code\":\"error\",\"error\":\"libmygoplugin.so is not loaded\"}";

static JavaVM *g_vm = NULL;
static jclass g_bridge_class = NULL;   /* global ref */
static jmethodID g_on_host_callback = NULL;

/* ---- small helpers ------------------------------------------------------ */

/* Writes s, JSON-escaped (without quotes), into out (always NUL-terminated). */
static void json_escape(const char *s, char *out, size_t cap) {
    size_t n = 0;
    if (cap == 0) return;
    for (; s && *s && n + 7 < cap; s++) {
        unsigned char c = (unsigned char)*s;
        if (c == '"' || c == '\\') {
            out[n++] = '\\';
            out[n++] = (char)c;
        } else if (c < 0x20) {
            n += (size_t)snprintf(out + n, cap - n, "\\u%04x", c);
        } else {
            out[n++] = (char)c;
        }
    }
    out[n] = '\0';
}

static char *err_envelope_dup(const char *code, const char *msg) {
    char esc[512];
    char buf[640];
    json_escape(msg, esc, sizeof esc);
    snprintf(buf, sizeof buf, "{\"ok\":false,\"code\":\"%s\",\"error\":\"%s\"}", code, esc);
    return strdup(buf);
}

static int load_engine(void) {
    void *h = dlopen("libmygoplugin.so", RTLD_NOW | RTLD_LOCAL);
    if (h == NULL) {
        const char *why = dlerror();
        char esc[600];
        json_escape(why ? why : "dlopen failed", esc, sizeof esc);
        snprintf(g_engine_error, sizeof g_engine_error,
                 "{\"ok\":false,\"code\":\"error\",\"error\":\"failed to load libmygoplugin.so: %s\"}", esc);
        LOGE("dlopen(libmygoplugin.so): %s", why ? why : "?");
        return 0;
    }

    int missing = 0;
    char missing_name[64] = "";
#define SYM(field, name)                                                       \
    do {                                                                       \
        *(void **)(&E.field) = dlsym(h, name);                                 \
        if (E.field == NULL && !missing) {                                     \
            missing = 1;                                                       \
            snprintf(missing_name, sizeof missing_name, "%s", name);           \
        }                                                                      \
    } while (0)
    SYM(free_string, "mygo_free_string");
    SYM(set_host_callback, "mygo_set_host_callback");
    SYM(init, "mygo_init");
    SYM(set_language, "mygo_set_language");
    SYM(set_http_proxy, "mygo_set_http_proxy");
    SYM(set_github_token, "mygo_set_github_token");
    SYM(set_github_mirror, "mygo_set_github_mirror");
    SYM(discover, "mygo_discover");
    SYM(list_plugins, "mygo_list_plugins");
    SYM(call, "mygo_call");
    SYM(lt_call, "mygo_lt_call");
    SYM(headers_for, "mygo_headers_for");
    SYM(get_setting, "mygo_get_setting");
    SYM(set_setting, "mygo_set_setting");
    SYM(grant_process, "mygo_grant_process");
    SYM(retain_session, "mygo_retain_session");
    SYM(release_session, "mygo_release_session");
    SYM(reload_plugin, "mygo_reload_plugin");
    SYM(close_plugin, "mygo_close_plugin");
    SYM(close_all, "mygo_close_all");
    SYM(trim_memory, "mygo_trim_memory");
    SYM(flush_connections, "mygo_flush_connections");
    SYM(remove_plugin, "mygo_remove_plugin");
    SYM(community_search, "mygo_community_search");
    SYM(community_refresh, "mygo_community_refresh");
    SYM(check_update, "mygo_check_update");
    SYM(fetch_repo, "mygo_fetch_repo");
    SYM(open_local, "mygo_open_local");
    SYM(sign_in, "mygo_sign_in");
    SYM(cancel_sign_in, "mygo_cancel_sign_in");
    SYM(confirm_install, "mygo_confirm_install");
    SYM(confirm_install_mode, "mygo_confirm_install_mode");
    SYM(discard_pending, "mygo_discard_pending");
#undef SYM

    if (missing) {
        snprintf(g_engine_error, sizeof g_engine_error,
                 "{\"ok\":false,\"code\":\"error\",\"error\":\"libmygoplugin.so lacks %s\"}", missing_name);
        LOGE("libmygoplugin.so lacks %s", missing_name);
        /* Keep the handle: unloading a Go runtime is never safe. */
        memset(&E, 0, sizeof E);
        return 0;
    }
    E.handle = h;
    return 1;
}

/* Clears a pending Java exception (if any); returns whether there was one. */
static int clear_exception(JNIEnv *env) {
    if (!(*env)->ExceptionCheck(env)) return 0;
    (*env)->ExceptionClear(env);
    return 1;
}

/* bytes_dup's failures: a copy that failed, or an input Go would only see a prefix of. */
#define DUP_FAILED (-1)
#define DUP_EMBEDDED_NUL (-2)

/*
 * A byte[] (UTF-8, may be null) as a malloc'd NUL-terminated string ("" for
 * null) in *out. Returns 0 on success; on any failure it clears the
 * exception, frees what it allocated, sets *out to NULL and returns
 * DUP_FAILED (allocation, a pending exception) or DUP_EMBEDDED_NUL (a NUL
 * byte inside the array: Go's C string would silently end there, so a
 * plugin id, URL or JSON argument could be truncated into another one), so
 * the caller never hands Go a partial buffer.
 */
static int bytes_dup(JNIEnv *env, jbyteArray arr, char **out) {
    *out = NULL;
    jsize len = 0;
    if (arr != NULL) {
        len = (*env)->GetArrayLength(env, arr);
        if (clear_exception(env) || len < 0) return DUP_FAILED;
    }
    char *buf = (char *)malloc((size_t)len + 1);
    if (buf == NULL) return DUP_FAILED;
    if (len > 0) {
        (*env)->GetByteArrayRegion(env, arr, 0, len, (jbyte *)buf);
        if (clear_exception(env)) {
            free(buf);
            return DUP_FAILED;
        }
        if (memchr(buf, '\0', (size_t)len) != NULL) {
            free(buf);
            return DUP_EMBEDDED_NUL;
        }
    }
    buf[len] = '\0';
    *out = buf;
    return 0;
}

/*
 * s as a new byte[]. On failure (too large for a jsize, OutOfMemoryError,
 * ArrayIndexOutOfBounds) it clears the exception and returns NULL with nothing
 * pending; callers turn that into an envelope (or a null Kotlin reads as one).
 */
static jbyteArray cstr_to_bytes(JNIEnv *env, const char *s) {
    size_t n = s ? strlen(s) : 0;
    if (n > (size_t)INT32_MAX) return NULL;
    jbyteArray arr = (*env)->NewByteArray(env, (jsize)n);
    if (arr == NULL || clear_exception(env)) {
        if (arr != NULL) (*env)->DeleteLocalRef(env, arr);
        return NULL;
    }
    if (n > 0) {
        (*env)->SetByteArrayRegion(env, arr, 0, (jsize)n, (const jbyte *)s);
        if (clear_exception(env)) {
            (*env)->DeleteLocalRef(env, arr);
            return NULL;
        }
    }
    return arr;
}

static const char kOomEnvelope[] = "{\"ok\":false,\"code\":\"error\",\"error\":\"out of memory\"}";
static const char kTooLargeEnvelope[] =
    "{\"ok\":false,\"code\":\"error\",\"error\":\"engine response could not be handed to Java\"}";

/*
 * Converts the engine's answer to byte[] and always frees it. When the copy
 * fails, a short error envelope is tried instead; if even that fails the
 * result is NULL with no exception pending (NativeBridge reads null as an
 * error envelope).
 */
static jbyteArray take_result(JNIEnv *env, char *res) {
    if (res == NULL) {
        return cstr_to_bytes(env, "{\"ok\":false,\"code\":\"error\",\"error\":\"engine returned null\"}");
    }
    jbyteArray out = cstr_to_bytes(env, res);
    E.free_string(res);
    if (out == NULL) out = cstr_to_bytes(env, kTooLargeEnvelope);
    return out;
}

static jbyteArray not_loaded(JNIEnv *env) { return cstr_to_bytes(env, g_engine_error); }

static const char kEmbeddedNulEnvelope[] =
    "{\"ok\":false,\"code\":\"error\",\"error\":\"invalid UTF-8 input: embedded NUL\"}";

/* An input copy failed (bytes_dup's rc): an envelope, never a call into Go. */
static jbyteArray input_error(JNIEnv *env, int rc) {
    return cstr_to_bytes(env, rc == DUP_EMBEDDED_NUL ? kEmbeddedNulEnvelope : kOomEnvelope);
}

/* ---- host callback trampoline (Go -> Kotlin) ---------------------------- */

static void host_free(char *p) { free(p); }

static char *host_callback_trampoline(const char *op, const char *payload, uintptr_t user_data) {
    (void)user_data;
    if (g_vm == NULL || g_bridge_class == NULL || g_on_host_callback == NULL) {
        return err_envelope_dup("error", "host callback is not ready");
    }

    JNIEnv *env = NULL;
    int attached = 0;
    jint rc = (*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6);
    if (rc == JNI_EDETACHED) {
        JavaVMAttachArgs args = {JNI_VERSION_1_6, "mygo-go-cb", NULL};
        if ((*g_vm)->AttachCurrentThread(g_vm, &env, &args) != JNI_OK || env == NULL) {
            return err_envelope_dup("error", "AttachCurrentThread failed");
        }
        attached = 1;
    } else if (rc != JNI_OK || env == NULL) {
        return err_envelope_dup("error", "GetEnv failed");
    }

    char *result = NULL;
    if ((*env)->PushLocalFrame(env, 8) != JNI_OK) {
        (*env)->ExceptionClear(env);
        result = err_envelope_dup("error", "PushLocalFrame failed");
        goto out;
    }

    jbyteArray jop = cstr_to_bytes(env, op);
    jbyteArray jpayload = jop != NULL ? cstr_to_bytes(env, payload) : NULL;
    jbyteArray jres = NULL;
    if (jop == NULL || jpayload == NULL) {
        result = err_envelope_dup("error", "host callback arguments could not be handed to Java");
        goto pop;
    }
    jres = (jbyteArray)(*env)->CallStaticObjectMethod(env, g_bridge_class, g_on_host_callback, jop, jpayload);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env); /* logs and clears */
        (*env)->ExceptionClear(env);
        result = err_envelope_dup("error", "host callback threw a Java exception");
        goto pop;
    }
    if (jres == NULL) {
        result = err_envelope_dup("error", "host callback returned null");
        goto pop;
    }
    jsize n = (*env)->GetArrayLength(env, jres);
    if (clear_exception(env) || n < 0) {
        result = err_envelope_dup("error", "host callback result is unreadable");
        goto pop;
    }
    result = (char *)malloc((size_t)n + 1);
    if (result == NULL) goto pop; /* "out of memory" below */
    if (n > 0) {
        (*env)->GetByteArrayRegion(env, jres, 0, n, (jbyte *)result);
        if (clear_exception(env)) {
            free(result);
            result = err_envelope_dup("error", "host callback result could not be copied");
            goto pop;
        }
        if (memchr(result, '\0', (size_t)n) != NULL) {
            free(result);
            result = err_envelope_dup("error", "invalid UTF-8 input: embedded NUL");
            goto pop;
        }
    }
    result[n] = '\0';

pop:
    /* PopLocalFrame frees jop, jpayload and jres. */
    (*env)->PopLocalFrame(env, NULL);

out:
    if (attached) (*g_vm)->DetachCurrentThread(g_vm);
    if (result == NULL) {
        /* strdup may fail too; Go treats NULL as "host callback returned null". */
        result = strdup("{\"ok\":false,\"error\":\"out of memory\"}");
    }
    return result;
}

/* ---- JNI natives (Kotlin -> Go) ----------------------------------------- */

static jbyteArray n_status(JNIEnv *env, jclass cls) {
    (void)cls;
    if (!g_engine_ok) return not_loaded(env);
    return cstr_to_bytes(env, "{\"ok\":true}");
}

static void n_set_host_callback(JNIEnv *env, jclass cls, jboolean enabled) {
    (void)env;
    (void)cls;
    if (!g_engine_ok || !enabled) return;
    /*
     * Process-lifetime registration: the engine ignores a NULL callback (it
     * never clears it under in-flight goroutines), and the trampoline only
     * uses process-lifetime globals, so user_data is unused (0).
     */
    E.set_host_callback(host_callback_trampoline, host_free, (uintptr_t)0);
}

static jbyteArray n_init(JNIEnv *env, jclass cls, jbyteArray plugins_dir, jbyteArray data_dir,
                         jbyteArray app_version, jbyteArray lang, jlong memory_limit) {
    (void)cls;
    if (!g_engine_ok) return not_loaded(env);
    char *a = NULL, *b = NULL, *c = NULL, *d = NULL;
    jbyteArray out;
    int rc;
    if ((rc = bytes_dup(env, plugins_dir, &a)) == 0 && (rc = bytes_dup(env, data_dir, &b)) == 0 &&
        (rc = bytes_dup(env, app_version, &c)) == 0 && (rc = bytes_dup(env, lang, &d)) == 0) {
        out = take_result(env, E.init(a, b, c, d, (int64_t)memory_limit));
    } else {
        out = input_error(env, rc);
    }
    free(a);
    free(b);
    free(c);
    free(d);
    return out;
}

static jbyteArray call_s0(JNIEnv *env, fn_s0_t fn) {
    if (!g_engine_ok) return not_loaded(env);
    return take_result(env, fn());
}

static jbyteArray call_s1(JNIEnv *env, fn_s1_t fn, jbyteArray x) {
    if (!g_engine_ok) return not_loaded(env);
    char *a = NULL;
    int rc = bytes_dup(env, x, &a);
    if (rc != 0) return input_error(env, rc);
    jbyteArray out = take_result(env, fn(a));
    free(a);
    return out;
}

static jbyteArray call_s2(JNIEnv *env, fn_s2_t fn, jbyteArray x, jbyteArray y) {
    if (!g_engine_ok) return not_loaded(env);
    char *a = NULL, *b = NULL;
    jbyteArray out;
    int rc;
    if ((rc = bytes_dup(env, x, &a)) == 0 && (rc = bytes_dup(env, y, &b)) == 0) {
        out = take_result(env, fn(a, b));
    } else {
        out = input_error(env, rc);
    }
    free(a);
    free(b);
    return out;
}

static jbyteArray call_s3(JNIEnv *env, fn_s3_t fn, jbyteArray x, jbyteArray y, jbyteArray z) {
    if (!g_engine_ok) return not_loaded(env);
    char *a = NULL, *b = NULL, *c = NULL;
    jbyteArray out;
    int rc;
    if ((rc = bytes_dup(env, x, &a)) == 0 && (rc = bytes_dup(env, y, &b)) == 0 &&
        (rc = bytes_dup(env, z, &c)) == 0) {
        out = take_result(env, fn(a, b, c));
    } else {
        out = input_error(env, rc);
    }
    free(a);
    free(b);
    free(c);
    return out;
}

static jbyteArray call_si(JNIEnv *env, fn_si_t fn, jbyteArray x, jint i) {
    if (!g_engine_ok) return not_loaded(env);
    char *a = NULL;
    int rc = bytes_dup(env, x, &a);
    if (rc != 0) return input_error(env, rc);
    jbyteArray out = take_result(env, fn(a, (int)i));
    free(a);
    return out;
}

/* A void call whose input could not be copied is skipped (nothing to report). */
static void call_v1(JNIEnv *env, fn_v1_t fn, jbyteArray x) {
    if (!g_engine_ok) return;
    char *a = NULL;
    int rc = bytes_dup(env, x, &a);
    if (rc != 0) {
        LOGW("dropping a void engine call: %s",
             rc == DUP_EMBEDDED_NUL ? "its argument has an embedded NUL" : "its argument could not be copied");
        return;
    }
    fn(a);
    free(a);
}

#define S0(name, field) \
    static jbyteArray name(JNIEnv *env, jclass cls) { (void)cls; return call_s0(env, E.field); }
#define S1(name, field)                                                    \
    static jbyteArray name(JNIEnv *env, jclass cls, jbyteArray a) {        \
        (void)cls;                                                         \
        return call_s1(env, E.field, a);              \
    }
#define S2(name, field)                                                          \
    static jbyteArray name(JNIEnv *env, jclass cls, jbyteArray a, jbyteArray b) { \
        (void)cls;                                                               \
        return call_s2(env, E.field, a, b);                 \
    }
#define S3(name, field)                                                                        \
    static jbyteArray name(JNIEnv *env, jclass cls, jbyteArray a, jbyteArray b, jbyteArray c) { \
        (void)cls;                                                                             \
        return call_s3(env, E.field, a, b, c);                            \
    }
#define SI(name, field)                                                    \
    static jbyteArray name(JNIEnv *env, jclass cls, jbyteArray a, jint i) { \
        (void)cls;                                                         \
        return call_si(env, E.field, a, i);           \
    }
#define V1(name, field)                                              \
    static void name(JNIEnv *env, jclass cls, jbyteArray a) {         \
        (void)cls;                                                   \
        call_v1(env, E.field, a);               \
    }

S1(n_set_language, set_language)
S1(n_set_http_proxy, set_http_proxy)
S1(n_set_github_token, set_github_token)
S1(n_set_github_mirror, set_github_mirror)
S0(n_discover, discover)
S0(n_list_plugins, list_plugins)
S3(n_call, call)
S2(n_lt_call, lt_call)
S3(n_headers_for, headers_for)
S2(n_get_setting, get_setting)
S3(n_set_setting, set_setting)
SI(n_grant_process, grant_process)
V1(n_retain_session, retain_session)
S1(n_release_session, release_session)
S1(n_reload_plugin, reload_plugin)
V1(n_close_plugin, close_plugin)
S1(n_remove_plugin, remove_plugin)
SI(n_community_search, community_search)
SI(n_community_refresh, community_refresh)
S1(n_check_update, check_update)
S1(n_fetch_repo, fetch_repo)
S1(n_open_local, open_local)
S2(n_sign_in, sign_in)
S2(n_cancel_sign_in, cancel_sign_in)
SI(n_confirm_install, confirm_install)
SI(n_confirm_install_mode, confirm_install_mode)
V1(n_discard_pending, discard_pending)

static void n_close_all(JNIEnv *env, jclass cls) {
    (void)env;
    (void)cls;
    if (g_engine_ok) E.close_all();
}

static jbyteArray n_trim_memory(JNIEnv *env, jclass cls, jint aggressive) {
    (void)cls;
    if (!g_engine_ok) return not_loaded(env);
    return take_result(env, E.trim_memory((int)aggressive));
}

static void n_flush_connections(JNIEnv *env, jclass cls) {
    (void)env;
    (void)cls;
    if (g_engine_ok) E.flush_connections();
}

#define B "[B"
static const JNINativeMethod kMethods[] = {
    {"nativeStatus", "()" B, (void *)n_status},
    {"nativeSetHostCallback", "(Z)V", (void *)n_set_host_callback},
    {"nativeInit", "(" B B B B "J)" B, (void *)n_init},
    {"nativeSetLanguage", "(" B ")" B, (void *)n_set_language},
    {"nativeSetHttpProxy", "(" B ")" B, (void *)n_set_http_proxy},
    {"nativeSetGithubToken", "(" B ")" B, (void *)n_set_github_token},
    {"nativeSetGithubMirror", "(" B ")" B, (void *)n_set_github_mirror},
    {"nativeDiscover", "()" B, (void *)n_discover},
    {"nativeListPlugins", "()" B, (void *)n_list_plugins},
    {"nativeCall", "(" B B B ")" B, (void *)n_call},
    {"nativeLtCall", "(" B B ")" B, (void *)n_lt_call},
    {"nativeHeadersFor", "(" B B B ")" B, (void *)n_headers_for},
    {"nativeGetSetting", "(" B B ")" B, (void *)n_get_setting},
    {"nativeSetSetting", "(" B B B ")" B, (void *)n_set_setting},
    {"nativeGrantProcess", "(" B "I)" B, (void *)n_grant_process},
    {"nativeRetainSession", "(" B ")V", (void *)n_retain_session},
    {"nativeReleaseSession", "(" B ")" B, (void *)n_release_session},
    {"nativeReloadPlugin", "(" B ")" B, (void *)n_reload_plugin},
    {"nativeClosePlugin", "(" B ")V", (void *)n_close_plugin},
    {"nativeCloseAll", "()V", (void *)n_close_all},
    {"nativeTrimMemory", "(I)" B, (void *)n_trim_memory},
    {"nativeFlushConnections", "()V", (void *)n_flush_connections},
    {"nativeRemovePlugin", "(" B ")" B, (void *)n_remove_plugin},
    {"nativeCommunitySearch", "(" B "I)" B, (void *)n_community_search},
    {"nativeCommunityRefresh", "(" B "I)" B, (void *)n_community_refresh},
    {"nativeCheckUpdate", "(" B ")" B, (void *)n_check_update},
    {"nativeFetchRepo", "(" B ")" B, (void *)n_fetch_repo},
    {"nativeOpenLocal", "(" B ")" B, (void *)n_open_local},
    {"nativeSignIn", "(" B B ")" B, (void *)n_sign_in},
    {"nativeCancelSignIn", "(" B B ")" B, (void *)n_cancel_sign_in},
    {"nativeConfirmInstall", "(" B "I)" B, (void *)n_confirm_install},
    {"nativeConfirmInstallMode", "(" B "I)" B, (void *)n_confirm_install_mode},
    {"nativeDiscardPending", "(" B ")V", (void *)n_discard_pending},
};
#undef B

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK || env == NULL) {
        return JNI_ERR;
    }
    g_vm = vm;

    jclass local = (*env)->FindClass(env, BRIDGE_CLASS);
    if (local == NULL) {
        LOGE("FindClass(%s) failed", BRIDGE_CLASS);
        return JNI_ERR;
    }
    g_bridge_class = (jclass)(*env)->NewGlobalRef(env, local);
    (*env)->DeleteLocalRef(env, local);
    if (g_bridge_class == NULL) return JNI_ERR;

    g_on_host_callback = (*env)->GetStaticMethodID(env, g_bridge_class, "onHostCallbackRaw", "([B[B)[B");
    if (g_on_host_callback == NULL) {
        LOGE("NativeBridge.onHostCallbackRaw([B[B)[B not found");
        return JNI_ERR;
    }

    if ((*env)->RegisterNatives(env, g_bridge_class, kMethods,
                                (jint)(sizeof kMethods / sizeof kMethods[0])) != JNI_OK) {
        LOGE("RegisterNatives failed");
        return JNI_ERR;
    }

    g_engine_ok = load_engine();
    if (!g_engine_ok) LOGW("engine unavailable: %s", g_engine_error);
    return JNI_VERSION_1_6;
}
