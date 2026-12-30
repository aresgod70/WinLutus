/*
 * Reopens or recreates the PulseAudio AAudio sink after an audio route change.
 *
 * reopenSink suspends and resumes the sink: WinLutus's module-aaudio-sink then
 * closes its AAudio stream and opens one on the current route, and the playing
 * streams stay where they are. recreateSink is the fallback described below.
 *
 * When the Android output route changes (Bluetooth, USB or wired headset
 * connected or removed), AAudio disconnects the sink's output stream and a
 * disconnected stream cannot be started again, so the game goes silent.
 * This loads a new module-aaudio-sink (which opens a stream on the current
 * route), moves every playing stream to it, makes it the default sink and
 * unloads the old AAudio sinks.
 *
 * libpulse is loaded at run time and only its public client API is used.
 */

#include <jni.h>
#include <dlfcn.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <android/log.h>

#define TAG "PulseCtl"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

#define INVALID_INDEX ((uint32_t)-1)
#define MAX_SINKS 16
#define MAX_INPUTS 64
#define MAX_ITERATIONS 2000

/* Public libpulse ABI */
enum { CTX_UNCONNECTED, CTX_CONNECTING, CTX_AUTHORIZING, CTX_SETTING_NAME, CTX_READY, CTX_FAILED, CTX_TERMINATED };
enum { OP_RUNNING, OP_DONE, OP_CANCELLED };
enum { CTX_NOAUTOSPAWN = 1 };

typedef struct { int format; uint32_t rate; uint8_t channels; } sample_spec;
typedef struct { uint8_t channels; int map[32]; } channel_map;
typedef struct { uint8_t channels; uint32_t values[32]; } cvolume;

/* Leading members of pa_sink_info */
typedef struct {
    const char *name;
    uint32_t index;
    const char *description;
    sample_spec spec;
    channel_map map;
    uint32_t owner_module;
} sink_info;

/* Leading member of pa_sink_input_info */
typedef struct {
    uint32_t index;
} sink_input_info;

typedef void mainloop;
typedef void mainloop_api;
typedef void context;
typedef void operation;

typedef void (*success_cb)(context *c, int success, void *userdata);
typedef void (*index_cb)(context *c, uint32_t idx, void *userdata);
typedef void (*sink_info_cb)(context *c, const sink_info *i, int eol, void *userdata);
typedef void (*sink_input_info_cb)(context *c, const sink_input_info *i, int eol, void *userdata);

static struct {
    mainloop *(*mainloop_new)(void);
    mainloop_api *(*mainloop_get_api)(mainloop *m);
    int (*mainloop_iterate)(mainloop *m, int block, int *retval);
    void (*mainloop_free)(mainloop *m);
    context *(*context_new)(mainloop_api *api, const char *name);
    int (*context_connect)(context *c, const char *server, int flags, const void *spawn_api);
    int (*context_get_state)(context *c);
    void (*context_disconnect)(context *c);
    void (*context_unref)(context *c);
    int (*operation_get_state)(operation *o);
    void (*operation_unref)(operation *o);
    operation *(*context_load_module)(context *c, const char *name, const char *argument, index_cb cb, void *userdata);
    operation *(*context_unload_module)(context *c, uint32_t idx, success_cb cb, void *userdata);
    operation *(*context_get_sink_info_list)(context *c, sink_info_cb cb, void *userdata);
    operation *(*context_get_sink_input_info_list)(context *c, sink_input_info_cb cb, void *userdata);
    operation *(*context_move_sink_input_by_index)(context *c, uint32_t idx, uint32_t sink_idx, success_cb cb, void *userdata);
    operation *(*context_set_default_sink)(context *c, const char *name, success_cb cb, void *userdata);
    operation *(*context_suspend_sink_by_name)(context *c, const char *name, int suspend, success_cb cb, void *userdata);
    uint32_t (*sw_volume_from_linear)(double v);
    operation *(*context_set_sink_volume_by_name)(context *c, const char *name, const cvolume *volume, success_cb cb, void *userdata);
    operation *(*context_set_sink_mute_by_name)(context *c, const char *name, int mute, success_cb cb, void *userdata);
} pa;

static int load_libpulse(void) {
    static int loaded = 0;
    if (loaded) return 1;

    void *lib = dlopen("libpulse.so", RTLD_NOW);
    if (!lib) {
        LOGW("dlopen libpulse.so failed: %s", dlerror());
        return 0;
    }

#define LOAD(field, symbol) if (!(*(void **)&pa.field = dlsym(lib, symbol))) { LOGW("missing %s", symbol); return 0; }
    LOAD(mainloop_new, "pa_mainloop_new");
    LOAD(mainloop_get_api, "pa_mainloop_get_api");
    LOAD(mainloop_iterate, "pa_mainloop_iterate");
    LOAD(mainloop_free, "pa_mainloop_free");
    LOAD(context_new, "pa_context_new");
    LOAD(context_connect, "pa_context_connect");
    LOAD(context_get_state, "pa_context_get_state");
    LOAD(context_disconnect, "pa_context_disconnect");
    LOAD(context_unref, "pa_context_unref");
    LOAD(operation_get_state, "pa_operation_get_state");
    LOAD(operation_unref, "pa_operation_unref");
    LOAD(context_load_module, "pa_context_load_module");
    LOAD(context_unload_module, "pa_context_unload_module");
    LOAD(context_get_sink_info_list, "pa_context_get_sink_info_list");
    LOAD(context_get_sink_input_info_list, "pa_context_get_sink_input_info_list");
    LOAD(context_move_sink_input_by_index, "pa_context_move_sink_input_by_index");
    LOAD(context_set_default_sink, "pa_context_set_default_sink");
    LOAD(context_suspend_sink_by_name, "pa_context_suspend_sink_by_name");
    LOAD(sw_volume_from_linear, "pa_sw_volume_from_linear");
    LOAD(context_set_sink_volume_by_name, "pa_context_set_sink_volume_by_name");
    LOAD(context_set_sink_mute_by_name, "pa_context_set_sink_mute_by_name");
#undef LOAD

    loaded = 1;
    return 1;
}

typedef struct {
    uint32_t module_index;
    struct { uint32_t index; uint32_t owner_module; uint8_t channels; char name[128]; } sinks[MAX_SINKS];
    int sink_count;
    uint32_t inputs[MAX_INPUTS];
    int input_count;
} state;

static void on_index(context *c, uint32_t idx, void *userdata) {
    ((state *)userdata)->module_index = idx;
}

static void on_success(context *c, int success, void *userdata) {
    if (!success) LOGW("%s failed", (const char *)userdata);
}

static void on_sink(context *c, const sink_info *i, int eol, void *userdata) {
    state *s = userdata;
    if (eol || !i || s->sink_count >= MAX_SINKS) return;
    s->sinks[s->sink_count].index = i->index;
    s->sinks[s->sink_count].owner_module = i->owner_module;
    s->sinks[s->sink_count].channels = i->spec.channels;
    snprintf(s->sinks[s->sink_count].name, sizeof(s->sinks[0].name), "%s", i->name ? i->name : "");
    s->sink_count++;
}

static void on_sink_input(context *c, const sink_input_info *i, int eol, void *userdata) {
    state *s = userdata;
    if (eol || !i || s->input_count >= MAX_INPUTS) return;
    s->inputs[s->input_count++] = i->index;
}

static int wait_operation(mainloop *m, operation *o) {
    if (!o) return 0;
    int i;
    for (i = 0; i < MAX_ITERATIONS && pa.operation_get_state(o) == OP_RUNNING; i++) {
        if (pa.mainloop_iterate(m, 1, NULL) < 0) break;
    }
    int done = pa.operation_get_state(o) == OP_DONE;
    pa.operation_unref(o);
    return done;
}

static int is_aaudio_sink(const char *name) {
    return strncmp(name, "AAudioSink", 10) == 0;
}

static context *connect_context(mainloop *m, const char *server) {
    context *c = pa.context_new(pa.mainloop_get_api(m), "WinLutus");
    if (!c) return NULL;

    if (pa.context_connect(c, server, CTX_NOAUTOSPAWN, NULL) >= 0) {
        int i, ctx_state = CTX_CONNECTING;
        for (i = 0; i < MAX_ITERATIONS; i++) {
            ctx_state = pa.context_get_state(c);
            if (ctx_state == CTX_READY || ctx_state == CTX_FAILED || ctx_state == CTX_TERMINATED) break;
            if (pa.mainloop_iterate(m, 1, NULL) < 0) break;
        }
        if (ctx_state == CTX_READY) return c;
    }

    LOGW("cannot connect to %s", server);
    pa.context_disconnect(c);
    pa.context_unref(c);
    return NULL;
}

static int reopen_sink(const char *server, const char *sink_name) {
    int result = 0;
    mainloop *m = pa.mainloop_new();
    if (!m) return 0;

    context *c = connect_context(m, server);
    if (!c) {
        pa.mainloop_free(m);
        return 0;
    }

    if (wait_operation(m, pa.context_suspend_sink_by_name(c, sink_name, 1, on_success, "suspend sink")) &&
        wait_operation(m, pa.context_suspend_sink_by_name(c, sink_name, 0, on_success, "resume sink"))) {
        LOGI("sink %s reopened", sink_name);
        result = 1;
    }

    pa.context_disconnect(c);
    pa.context_unref(c);
    pa.mainloop_free(m);
    return result;
}

static int recreate_sink(const char *server, const char *module_args) {
    int i, result = 0;
    mainloop *m = pa.mainloop_new();
    if (!m) return 0;

    context *c = connect_context(m, server);
    if (!c) {
        pa.mainloop_free(m);
        return 0;
    }

    state s;
    memset(&s, 0, sizeof(s));
    s.module_index = INVALID_INDEX;

    if (!wait_operation(m, pa.context_load_module(c, "module-aaudio-sink", module_args, on_index, &s)) || s.module_index == INVALID_INDEX) {
        LOGW("cannot load module-aaudio-sink");
        goto out;
    }

    if (!wait_operation(m, pa.context_get_sink_info_list(c, on_sink, &s))) goto out;

    const char *new_name = NULL;
    uint32_t new_index = INVALID_INDEX;
    for (i = 0; i < s.sink_count; i++) {
        if (s.sinks[i].owner_module == s.module_index) {
            new_name = s.sinks[i].name;
            new_index = s.sinks[i].index;
            break;
        }
    }
    if (!new_name) {
        LOGW("new sink not found");
        wait_operation(m, pa.context_unload_module(c, s.module_index, on_success, "unload new module"));
        goto out;
    }

    wait_operation(m, pa.context_set_default_sink(c, new_name, on_success, "set default sink"));

    if (wait_operation(m, pa.context_get_sink_input_info_list(c, on_sink_input, &s))) {
        for (i = 0; i < s.input_count; i++)
            wait_operation(m, pa.context_move_sink_input_by_index(c, s.inputs[i], new_index, on_success, "move stream"));
    }

    for (i = 0; i < s.sink_count; i++) {
        if (s.sinks[i].owner_module != s.module_index && s.sinks[i].owner_module != INVALID_INDEX && is_aaudio_sink(s.sinks[i].name))
            wait_operation(m, pa.context_unload_module(c, s.sinks[i].owner_module, on_success, "unload old module"));
    }

    LOGI("sink recreated as %s, %d stream(s) moved", new_name, s.input_count);
    result = 1;

out:
    pa.context_disconnect(c);
    pa.context_unref(c);
    pa.mainloop_free(m);
    return result;
}

JNIEXPORT jboolean JNICALL
Java_com_winlator_xenvironment_components_PulseAudioComponent_recreateSink(JNIEnv *env, jclass cls, jstring server, jstring moduleArgs) {
    if (!load_libpulse()) return JNI_FALSE;

    const char *server_str = (*env)->GetStringUTFChars(env, server, NULL);
    const char *args_str = (*env)->GetStringUTFChars(env, moduleArgs, NULL);
    int result = recreate_sink(server_str, args_str);
    (*env)->ReleaseStringUTFChars(env, server, server_str);
    (*env)->ReleaseStringUTFChars(env, moduleArgs, args_str);
    return result ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_winlator_xenvironment_components_PulseAudioComponent_reopenSink(JNIEnv *env, jclass cls, jstring server, jstring sinkName) {
    if (!load_libpulse()) return JNI_FALSE;

    const char *server_str = (*env)->GetStringUTFChars(env, server, NULL);
    const char *name_str = (*env)->GetStringUTFChars(env, sinkName, NULL);
    int result = reopen_sink(server_str, name_str);
    (*env)->ReleaseStringUTFChars(env, server, server_str);
    (*env)->ReleaseStringUTFChars(env, sinkName, name_str);
    return result ? JNI_TRUE : JNI_FALSE;
}

static int set_sink_volume_and_mute(const char *server, const char *sink_name, float volume, int muted) {
    int i, result = 0;
    mainloop *m = pa.mainloop_new();
    if (!m) return 0;

    context *c = connect_context(m, server);
    if (!c) {
        pa.mainloop_free(m);
        return 0;
    }

    state s;
    memset(&s, 0, sizeof(s));
    const char *target_name = sink_name;
    uint8_t channels = 2;

    if (wait_operation(m, pa.context_get_sink_info_list(c, on_sink, &s))) {
        int found = 0;
        for (i = 0; i < s.sink_count; i++) {
            if (sink_name && strcmp(s.sinks[i].name, sink_name) == 0) {
                target_name = s.sinks[i].name;
                channels = s.sinks[i].channels;
                found = 1;
                break;
            }
        }
        if (!found) {
            for (i = 0; i < s.sink_count; i++) {
                if (is_aaudio_sink(s.sinks[i].name)) {
                    target_name = s.sinks[i].name;
                    channels = s.sinks[i].channels;
                    break;
                }
            }
        }
    }

    if (channels == 0 || channels > 32) channels = 2;
    double lin = volume <= 0.0f ? 0.0 : (double)volume;
    uint32_t pa_vol = pa.sw_volume_from_linear(lin);

    cvolume cv;
    memset(&cv, 0, sizeof(cv));
    cv.channels = channels;
    for (i = 0; i < channels; i++) cv.values[i] = pa_vol;

    int ok_vol = wait_operation(m, pa.context_set_sink_volume_by_name(c, target_name, &cv, on_success, "set sink volume"));
    int ok_mute = wait_operation(m, pa.context_set_sink_mute_by_name(c, target_name, muted ? 1 : 0, on_success, "set sink mute"));
    result = (ok_vol && ok_mute) ? 1 : 0;

    pa.context_disconnect(c);
    pa.context_unref(c);
    pa.mainloop_free(m);
    return result;
}

JNIEXPORT jboolean JNICALL
Java_com_winlator_xenvironment_components_PulseAudioComponent_setSinkVolumeAndMute(JNIEnv *env, jclass cls, jstring server, jstring sinkName, jfloat volume, jboolean muted) {
    if (!load_libpulse()) return JNI_FALSE;

    const char *server_str = (*env)->GetStringUTFChars(env, server, NULL);
    const char *name_str = (*env)->GetStringUTFChars(env, sinkName, NULL);
    int result = set_sink_volume_and_mute(server_str, name_str, (float)volume, muted ? 1 : 0);
    (*env)->ReleaseStringUTFChars(env, server, server_str);
    (*env)->ReleaseStringUTFChars(env, sinkName, name_str);
    return result ? JNI_TRUE : JNI_FALSE;
}
