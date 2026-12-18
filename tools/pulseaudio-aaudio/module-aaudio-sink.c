/***
  This file is part of PulseAudio.

  Copyright 2004-2008 Lennart Poettering
  Copyright 2026 WinLutus

  Android AAudio sink. Based on the AAudio sink of the Termux PulseAudio
  package (Tom Yan); this version renders ahead into a ring buffer, grows
  its buffering when playback runs short and follows output route changes
  without recreating the sink.

  PulseAudio is free software; you can redistribute it and/or modify
  it under the terms of the GNU Lesser General Public License as published
  by the Free Software Foundation; either version 2.1 of the License,
  or (at your option) any later version.

  PulseAudio is distributed in the hope that it will be useful, but
  WITHOUT ANY WARRANTY; without even the implied warranty of
  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
  General Public License for more details.

  You should have received a copy of the GNU Lesser General Public License
  along with PulseAudio; if not, see <http://www.gnu.org/licenses/>.
***/

#define _GNU_SOURCE
#ifdef HAVE_CONFIG_H
#include <config.h>
#endif

#include <stdatomic.h>
#include <stdlib.h>
#include <stdio.h>
#include <string.h>
#include <errno.h>
#include <fcntl.h>
#include <unistd.h>

#include <pulse/rtclock.h>
#include <pulse/timeval.h>
#include <pulse/xmalloc.h>

#include <pulsecore/i18n.h>
#include <pulsecore/macro.h>
#include <pulsecore/sink.h>
#include <pulsecore/sink-input.h>
#include <pulsecore/module.h>
#include <pulsecore/core-util.h>
#include <pulsecore/modargs.h>
#include <pulsecore/log.h>
#include <pulsecore/thread.h>
#include <pulsecore/thread-mq.h>
#include <pulsecore/rtpoll.h>

#include <android/log.h>
#include <aaudio/AAudio.h>

PA_MODULE_AUTHOR("WinLutus");
PA_MODULE_DESCRIPTION("Android AAudio sink");
PA_MODULE_VERSION(PACKAGE_VERSION);
PA_MODULE_LOAD_ONCE(false);
PA_MODULE_USAGE(
    "sink_name=<name for the sink> "
    "sink_properties=<properties for the sink> "
    "rate=<sampling rate> "
    "volume=<output volume> "
    "performance_mode=<performance mode: 0 (NONE), 1 (Low Latency), 2 (Power Saving)> "
    "latency_msec=<initial buffering in ms> "
);

int pa__init(pa_module *m);
int pa__get_n_used(pa_module *m);
void pa__done(pa_module *m);

#define DEFAULT_SINK_NAME "AAudioSink"
#define LOG_TAG "LutusAudio"
#define LOGI(...) do { __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__); pa_log_info(__VA_ARGS__); } while (0)

/* buffering ahead of the device (ms): starts at latency_msec, grows by STEP when
 * playback runs short (the game's audio thread or our IO thread came late) */
#define MIN_TARGET_MSEC 20
#define MAX_TARGET_MSEC 250
#define TARGET_STEP_MSEC 20
/* growth needs this many short reads within UNDERRUN_WINDOW, one alone is ignored */
#define UNDERRUN_COUNT 2
#define UNDERRUN_WINDOW_USEC (5 * PA_USEC_PER_SEC)
#define RING_MSEC (MAX_TARGET_MSEC * 2)

enum {
    SINK_MESSAGE_OPEN_STREAM = PA_SINK_MESSAGE_MAX,
};

struct userdata {
    pa_core *core;
    pa_module *module;
    pa_sink *sink;

    pa_thread *thread;
    pa_thread_mq thread_mq;
    pa_rtpoll *rtpoll;
    pa_fdsem *fdsem;
    pa_rtpoll_item *fdsem_item;

    /* the AAudio error callback asks the main thread to reopen the stream */
    int notify_pipe[2];
    pa_io_event *notify_event;

    pa_sample_spec ss;
    size_t frame_size;
    uint32_t rate;
    uint32_t pm;
    float volume;
    uint32_t latency_msec;

    AAudioStream *stream; /* owned by the IO thread */
    int32_t burst;
    int32_t last_xruns;

    /* single producer (IO thread) / single consumer (AAudio callback) ring, in frames */
    float *ring;
    uint32_t ring_frames;
    _Atomic uint64_t write_pos;
    _Atomic uint64_t read_pos;
    _Atomic uint32_t target_frames;
    _Atomic uint32_t short_reads;
    _Atomic bool primed; /* the IO thread has filled the ring since the stream opened */

    uint32_t seen_short_reads;
    pa_usec_t underrun_window_start;
    uint32_t underruns_in_window;
    uint64_t input_underrun_bytes; /* sum of the inputs' underrun_for, to see new underruns */
};

static const char* const valid_modargs[] = {
    "sink_name",
    "sink_properties",
    "rate",
    "volume",
    "performance_mode",
    "latency_msec",
    NULL
};

static uint32_t msec_to_frames(struct userdata *u, uint32_t msec) {
    return (uint32_t)((uint64_t)u->ss.rate * msec / 1000);
}

static aaudio_data_callback_result_t data_callback(AAudioStream *stream, void *userdata, void *audioData, int32_t numFrames) {
    struct userdata *u = userdata;
    float *out = audioData;
    uint32_t channels = u->ss.channels;
    uint64_t read = atomic_load_explicit(&u->read_pos, memory_order_relaxed);
    uint64_t write = atomic_load_explicit(&u->write_pos, memory_order_acquire);
    uint32_t avail = (uint32_t)(write - read);
    uint32_t count = avail < (uint32_t)numFrames ? avail : (uint32_t)numFrames;
    uint32_t done = 0;

    while (done < count) {
        uint32_t index = (uint32_t)((read + done) % u->ring_frames);
        uint32_t chunk = u->ring_frames - index;
        if (chunk > count - done) chunk = count - done;
        memcpy(out + (size_t)done * channels, u->ring + (size_t)index * channels, (size_t)chunk * channels * sizeof(float));
        done += chunk;
    }

    if (u->volume != 1.0f) {
        size_t samples = (size_t)count * channels;
        for (size_t i = 0; i < samples; i++) out[i] *= u->volume;
    }

    if (count < (uint32_t)numFrames) {
        memset(out + (size_t)count * channels, 0, (size_t)(numFrames - count) * channels * sizeof(float));
        if (atomic_load_explicit(&u->primed, memory_order_relaxed))
            atomic_fetch_add_explicit(&u->short_reads, 1, memory_order_relaxed);
    }
    atomic_store_explicit(&u->read_pos, read + count, memory_order_release);

    /* wake the IO thread early when the ring runs low */
    if (avail - count < atomic_load_explicit(&u->target_frames, memory_order_relaxed) / 2)
        pa_fdsem_post(u->fdsem);

    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

static void error_callback(AAudioStream *stream, void *userdata, aaudio_result_t error) {
    struct userdata *u = userdata;
    char c = 1;

    /* e.g. AAUDIO_ERROR_DISCONNECTED on a route change: a disconnected stream can't be
     * restarted, and it must not be closed from its own callback */
    __android_log_print(ANDROID_LOG_INFO, LOG_TAG, "stream error %d, reopening", error);
    if (write(u->notify_pipe[1], &c, 1) < 0) { /* the main thread is already notified */ }
}

static void close_stream(struct userdata *u) {
    if (!u->stream) return;
    AAudioStream_requestStop(u->stream);
    AAudioStream_close(u->stream);
    u->stream = NULL;
}

static void set_usage(AAudioStreamBuilder *builder) {
    if (__builtin_available(android 28, *)) {
        AAudioStreamBuilder_setUsage(builder, AAUDIO_USAGE_GAME);
        AAudioStreamBuilder_setContentType(builder, AAUDIO_CONTENT_TYPE_MUSIC);
    }
}

static int open_stream(struct userdata *u) {
    AAudioStreamBuilder *builder;
    aaudio_result_t res;
    int32_t capacity, size;
    uint32_t target;

    if ((res = AAudio_createStreamBuilder(&builder)) != AAUDIO_OK) {
        LOGI("AAudio_createStreamBuilder() failed: %d", res);
        return -1;
    }

    AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_NONE + u->pm);
    set_usage(builder);
    AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_FLOAT);
    AAudioStreamBuilder_setChannelCount(builder, u->ss.channels);
    if (u->ss.rate) AAudioStreamBuilder_setSampleRate(builder, u->ss.rate);
    else if (u->rate) AAudioStreamBuilder_setSampleRate(builder, u->rate);
    AAudioStreamBuilder_setDataCallback(builder, data_callback, u);
    AAudioStreamBuilder_setErrorCallback(builder, error_callback, u);

    res = AAudioStreamBuilder_openStream(builder, &u->stream);
    AAudioStreamBuilder_delete(builder);
    if (res != AAUDIO_OK) {
        LOGI("AAudioStreamBuilder_openStream() failed: %d", res);
        u->stream = NULL;
        return -1;
    }

    if (!u->ss.rate) {
        /* first open: the sink takes the device's rate */
        u->ss.rate = AAudioStream_getSampleRate(u->stream);
        u->frame_size = pa_frame_size(&u->ss);
    }
    else if ((uint32_t)AAudioStream_getSampleRate(u->stream) != u->ss.rate) {
        /* the device changed rate (e.g. Bluetooth at 44.1 kHz): keep the sink's rate,
         * AAudio resamples */
        AAudioStream_close(u->stream);
        u->stream = NULL;
        if (AAudio_createStreamBuilder(&builder) != AAUDIO_OK) return -1;
        AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_NONE + u->pm);
        set_usage(builder);
        AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_FLOAT);
        AAudioStreamBuilder_setChannelCount(builder, u->ss.channels);
        AAudioStreamBuilder_setSampleRate(builder, u->ss.rate);
        AAudioStreamBuilder_setDataCallback(builder, data_callback, u);
        AAudioStreamBuilder_setErrorCallback(builder, error_callback, u);
        res = AAudioStreamBuilder_openStream(builder, &u->stream);
        AAudioStreamBuilder_delete(builder);
        if (res != AAUDIO_OK) {
            LOGI("AAudioStreamBuilder_openStream() at %u Hz failed: %d", u->ss.rate, res);
            u->stream = NULL;
            return -1;
        }
    }

    /* two bursts in the device buffer, more after xruns (see check_xruns) */
    u->burst = AAudioStream_getFramesPerBurst(u->stream);
    if (u->burst <= 0) u->burst = (int32_t)msec_to_frames(u, 10);
    capacity = AAudioStream_getBufferCapacityInFrames(u->stream);
    size = AAudioStream_setBufferSizeInFrames(u->stream, u->burst * 2);
    u->last_xruns = AAudioStream_getXRunCount(u->stream);

    /* keep what was learned on the previous route, but at least two bursts */
    target = atomic_load(&u->target_frames);
    if (target < (uint32_t)u->burst * 2) target = (uint32_t)u->burst * 2;
    /* the ring holds twice the target, so the IO thread never writes over unread audio */
    if (u->ring_frames && target > u->ring_frames / 2) target = u->ring_frames / 2;
    atomic_store(&u->target_frames, target);
    atomic_store(&u->write_pos, 0);
    atomic_store(&u->read_pos, 0);
    atomic_store(&u->primed, false);

    LOGI("stream open: %u Hz, %d frames per burst, buffer %d of %d, ahead %u ms, mode %d, device %d",
         u->ss.rate, u->burst, size, capacity, target * 1000 / u->ss.rate,
         AAudioStream_getPerformanceMode(u->stream), AAudioStream_getDeviceId(u->stream));
    return 0;
}

static pa_usec_t get_latency(struct userdata *u) {
    uint64_t write = atomic_load(&u->write_pos), read = atomic_load(&u->read_pos);
    uint64_t frames = write - read;
    if (u->stream) frames += AAudioStream_getBufferSizeInFrames(u->stream);
    return pa_bytes_to_usec(frames * u->frame_size, &u->ss);
}

static void update_fixed_latency(struct userdata *u) {
    uint64_t frames = atomic_load(&u->target_frames);
    if (u->stream) frames += AAudioStream_getBufferSizeInFrames(u->stream);
    pa_sink_set_fixed_latency_within_thread(u->sink, pa_bytes_to_usec(frames * u->frame_size, &u->ss));
}

static void grow_target(struct userdata *u, const char *why) {
    uint32_t target = atomic_load(&u->target_frames);
    uint32_t max = msec_to_frames(u, MAX_TARGET_MSEC);
    if (max > u->ring_frames / 2) max = u->ring_frames / 2;
    if (target >= max) return;
    target += msec_to_frames(u, TARGET_STEP_MSEC);
    if (target > max) target = max;
    atomic_store(&u->target_frames, target);
    update_fixed_latency(u);
    LOGI("%s: buffering ahead now %u ms", why, target * 1000 / u->ss.rate);
}

/* playback ran short: count it, grow the buffering after repeated ones */
static void note_underrun(struct userdata *u, const char *why) {
    pa_usec_t now = pa_rtclock_now();
    if (now - u->underrun_window_start > UNDERRUN_WINDOW_USEC) {
        u->underrun_window_start = now;
        u->underruns_in_window = 0;
    }
    if (++u->underruns_in_window >= UNDERRUN_COUNT) {
        u->underruns_in_window = 0;
        grow_target(u, why);
    }
}

static void check_xruns(struct userdata *u) {
    int32_t xruns, size, capacity;
    if (!u->stream) return;
    xruns = AAudioStream_getXRunCount(u->stream);
    if (xruns <= u->last_xruns) return;
    u->last_xruns = xruns;
    size = AAudioStream_getBufferSizeInFrames(u->stream);
    capacity = AAudioStream_getBufferCapacityInFrames(u->stream);
    if (size + u->burst <= capacity) {
        size = AAudioStream_setBufferSizeInFrames(u->stream, size + u->burst);
        update_fixed_latency(u);
        LOGI("device xrun %d: device buffer now %d frames", xruns, size);
    }
}

/* a client stream that ran dry while playing (e.g. the game's audio thread came late) */
static void check_input_underruns(struct userdata *u) {
    pa_sink_input *i;
    void *state = NULL;
    uint64_t total = 0;
    bool playing = false;

    PA_HASHMAP_FOREACH(i, u->sink->thread_info.inputs, state) {
        if (i->thread_info.state != PA_SINK_INPUT_RUNNING) continue;
        if (i->thread_info.playing_for > 0) playing = true;
        if (i->thread_info.playing_for > 0 && i->thread_info.underrun_for > 0 && i->thread_info.underrun_for != (uint64_t)-1)
            total += i->thread_info.underrun_for;
    }
    /* underrun_for keeps growing while a stream is dry and is reset when data comes */
    if (playing && total > u->input_underrun_bytes && u->input_underrun_bytes == 0)
        note_underrun(u, "client stream ran dry");
    u->input_underrun_bytes = total;
}

static void fill_ring(struct userdata *u) {
    uint32_t target = atomic_load_explicit(&u->target_frames, memory_order_relaxed);
    uint64_t write = atomic_load_explicit(&u->write_pos, memory_order_relaxed);
    uint64_t read = atomic_load_explicit(&u->read_pos, memory_order_acquire);
    uint32_t avail = (uint32_t)(write - read);

    while (avail < target) {
        uint32_t index = (uint32_t)(write % u->ring_frames);
        uint32_t chunk = u->ring_frames - index;
        pa_memchunk memchunk;

        if (chunk > target - avail) chunk = target - avail;
        /* render in pieces of about one burst so the clients are asked for data in time */
        if (chunk > (uint32_t)u->burst) chunk = u->burst;

        memchunk.memblock = pa_memblock_new_fixed(u->core->mempool, u->ring + (size_t)index * u->ss.channels, chunk * u->frame_size, false);
        memchunk.index = 0;
        memchunk.length = chunk * u->frame_size;
        pa_sink_render_into_full(u->sink, &memchunk);
        pa_memblock_unref_fixed(memchunk.memblock);
        check_input_underruns(u);

        write += chunk;
        avail += chunk;
        atomic_store_explicit(&u->write_pos, write, memory_order_release);
    }
    atomic_store_explicit(&u->primed, true, memory_order_relaxed);
}

static int sink_process_msg(pa_msgobject *o, int code, void *data, int64_t offset, pa_memchunk *memchunk) {
    struct userdata *u = PA_SINK(o)->userdata;

    switch (code) {
        case PA_SINK_MESSAGE_GET_LATENCY:
            *((int64_t*)data) = (int64_t)get_latency(u);
            return 0;
        case SINK_MESSAGE_OPEN_STREAM:
            if (open_stream(u) < 0) return -1;
            update_fixed_latency(u);
            return 0;
    }

    return pa_sink_process_msg(o, code, data, offset, memchunk);
}

static int state_func_main(pa_sink *s, pa_sink_state_t state, pa_suspend_cause_t suspend_cause) {
    struct userdata *u = s->userdata;

    /* resuming: the stream was closed when the sink was suspended, open it on the
     * current route */
    if (s->state == PA_SINK_SUSPENDED && PA_SINK_IS_OPENED(state)) {
        if (pa_asyncmsgq_send(u->thread_mq.inq, PA_MSGOBJECT(u->sink), SINK_MESSAGE_OPEN_STREAM, NULL, 0, NULL) < 0)
            return -1;
    }
    return 0;
}

static int state_func_io(pa_sink *s, pa_sink_state_t state, pa_suspend_cause_t suspend_cause) {
    struct userdata *u = s->userdata;

    if (PA_SINK_IS_OPENED(s->thread_info.state) && (state == PA_SINK_SUSPENDED || state == PA_SINK_UNLINKED)) {
        close_stream(u);
    }
    else if ((s->thread_info.state == PA_SINK_SUSPENDED || s->thread_info.state == PA_SINK_INIT) && PA_SINK_IS_OPENED(state)) {
        if (u->stream) {
            /* the IO loop fills the ring right after this, the first callbacks may play silence */
            if (AAudioStream_requestStart(u->stream) != AAUDIO_OK) LOGI("AAudioStream_requestStart() failed");
        }
    }
    else if (s->thread_info.state == PA_SINK_INIT && state == PA_SINK_SUSPENDED) {
        close_stream(u);
    }
    return 0;
}

static void notify_cb(pa_mainloop_api *a, pa_io_event *e, int fd, pa_io_event_flags_t events, void *userdata) {
    struct userdata *u = userdata;
    char buf[16];

    while (read(fd, buf, sizeof(buf)) > 0);
    if (!PA_SINK_IS_LINKED(u->sink->state)) return;

    /* close the dead stream and open one on the new route; the sink and its client
     * streams stay as they are */
    pa_sink_suspend(u->sink, true, PA_SUSPEND_UNAVAILABLE);
    pa_sink_suspend(u->sink, false, PA_SUSPEND_UNAVAILABLE);
}

static void thread_func(void *userdata) {
    struct userdata *u = userdata;

    pa_log_debug("Thread starting up");
    pa_thread_mq_install(&u->thread_mq);

    for (;;) {
        int ret;
        uint32_t short_reads;

        if (PA_UNLIKELY(u->sink->thread_info.rewind_requested))
            pa_sink_process_rewind(u->sink, 0);

        if (PA_SINK_IS_OPENED(u->sink->thread_info.state) && u->stream) {
            short_reads = atomic_load(&u->short_reads);
            if (short_reads != u->seen_short_reads) {
                u->seen_short_reads = short_reads;
                note_underrun(u, "device read ran short");
            }
            check_xruns(u);
            fill_ring(u);
            /* wake up twice per burst, the callback wakes us earlier when the ring runs low */
            pa_rtpoll_set_timer_relative(u->rtpoll, pa_bytes_to_usec((size_t)u->burst * u->frame_size, &u->ss) / 2);
        }
        else pa_rtpoll_set_timer_disabled(u->rtpoll);

        if ((ret = pa_rtpoll_run(u->rtpoll)) < 0)
            goto fail;
        if (ret == 0)
            goto finish;
    }

fail:
    pa_asyncmsgq_post(u->thread_mq.outq, PA_MSGOBJECT(u->core), PA_CORE_MESSAGE_UNLOAD_MODULE, u->module, 0, NULL, NULL);
    pa_asyncmsgq_wait_for(u->thread_mq.inq, PA_MESSAGE_SHUTDOWN);

finish:
    pa_log_debug("Thread shutting down");
}

int pa__init(pa_module *m) {
    struct userdata *u = NULL;
    pa_channel_map map;
    pa_modargs *ma = NULL;
    pa_sink_new_data data;
    double volume = 1.0;

    pa_assert(m);

    m->userdata = u = pa_xnew0(struct userdata, 1);
    u->core = m->core;
    u->module = m;
    u->notify_pipe[0] = u->notify_pipe[1] = -1;
    u->rtpoll = pa_rtpoll_new();

    if (pa_thread_mq_init(&u->thread_mq, m->core->mainloop, u->rtpoll) < 0) {
        pa_log("pa_thread_mq_init() failed.");
        goto fail;
    }

    if (!(u->fdsem = pa_fdsem_new())) {
        pa_log("pa_fdsem_new() failed.");
        goto fail;
    }
    u->fdsem_item = pa_rtpoll_item_new_fdsem(u->rtpoll, PA_RTPOLL_EARLY, u->fdsem);

    if (pipe2(u->notify_pipe, O_CLOEXEC | O_NONBLOCK) < 0) {
        pa_log("pipe2() failed.");
        goto fail;
    }
    u->notify_event = m->core->mainloop->io_new(m->core->mainloop, u->notify_pipe[0], PA_IO_EVENT_INPUT, notify_cb, u);

    if (!(ma = pa_modargs_new(m->argument, valid_modargs))) {
        pa_log("Failed to parse module arguments.");
        goto fail;
    }

    u->ss = m->core->default_sample_spec;
    u->ss.format = PA_SAMPLE_FLOAT32LE;
    if (u->ss.channels != 1 && u->ss.channels != 2) u->ss.channels = 2;
    pa_channel_map_init_auto(&map, u->ss.channels, PA_CHANNEL_MAP_DEFAULT);
    pa_modargs_get_sample_rate(ma, &u->rate);

    pa_modargs_get_value_double(ma, "volume", &volume);
    u->volume = volume < 0 ? 0.0f : (float)volume;

    u->pm = AAUDIO_PERFORMANCE_MODE_LOW_LATENCY - AAUDIO_PERFORMANCE_MODE_NONE;
    pa_modargs_get_value_u32(ma, "performance_mode", &u->pm);
    if (u->pm > 2) u->pm = 1;

    u->latency_msec = 40;
    pa_modargs_get_value_u32(ma, "latency_msec", &u->latency_msec);
    if (u->latency_msec < MIN_TARGET_MSEC) u->latency_msec = MIN_TARGET_MSEC;
    if (u->latency_msec > MAX_TARGET_MSEC) u->latency_msec = MAX_TARGET_MSEC;

    u->ss.rate = 0;
    if (open_stream(u) < 0)
        goto fail;
    atomic_store(&u->target_frames, msec_to_frames(u, u->latency_msec));
    if (atomic_load(&u->target_frames) < (uint32_t)u->burst * 2) atomic_store(&u->target_frames, (uint32_t)u->burst * 2);

    u->ring_frames = msec_to_frames(u, RING_MSEC);
    if (u->ring_frames < (uint32_t)u->burst * 8) u->ring_frames = (uint32_t)u->burst * 8;
    if (atomic_load(&u->target_frames) > u->ring_frames / 2) atomic_store(&u->target_frames, u->ring_frames / 2);
    u->ring = pa_xnew0(float, (size_t)u->ring_frames * u->ss.channels);

    pa_sink_new_data_init(&data);
    data.driver = __FILE__;
    data.module = m;
    pa_sink_new_data_set_name(&data, pa_modargs_get_value(ma, "sink_name", DEFAULT_SINK_NAME));
    pa_sink_new_data_set_sample_spec(&data, &u->ss);
    pa_sink_new_data_set_channel_map(&data, &map);
    pa_proplist_sets(data.proplist, PA_PROP_DEVICE_DESCRIPTION, _("AAudio Output"));
    pa_proplist_sets(data.proplist, PA_PROP_DEVICE_CLASS, "abstract");

    if (pa_modargs_get_proplist(ma, "sink_properties", data.proplist, PA_UPDATE_REPLACE) < 0) {
        pa_log("Invalid properties");
        pa_sink_new_data_done(&data);
        goto fail;
    }

    u->sink = pa_sink_new(m->core, &data, PA_SINK_LATENCY);
    pa_sink_new_data_done(&data);

    if (!u->sink) {
        pa_log("Failed to create sink object.");
        goto fail;
    }

    u->sink->parent.process_msg = sink_process_msg;
    u->sink->set_state_in_main_thread = state_func_main;
    u->sink->set_state_in_io_thread = state_func_io;
    u->sink->userdata = u;

    pa_sink_set_asyncmsgq(u->sink, u->thread_mq.inq);
    pa_sink_set_rtpoll(u->sink, u->rtpoll);
    pa_sink_set_max_rewind(u->sink, 0);
    pa_sink_set_max_request(u->sink, (size_t)u->burst * u->frame_size);
    pa_sink_set_fixed_latency(u->sink, pa_bytes_to_usec(((size_t)atomic_load(&u->target_frames) + AAudioStream_getBufferSizeInFrames(u->stream)) * u->frame_size, &u->ss));

    if (!(u->thread = pa_thread_new("aaudio-sink", thread_func, u))) {
        pa_log("Failed to create thread.");
        goto fail;
    }

    pa_sink_put(u->sink);
    pa_modargs_free(ma);
    return 0;

fail:
    if (ma)
        pa_modargs_free(ma);
    pa__done(m);
    return -1;
}

int pa__get_n_used(pa_module *m) {
    struct userdata *u;

    pa_assert(m);
    pa_assert_se(u = m->userdata);

    return pa_sink_linked_by(u->sink);
}

void pa__done(pa_module *m) {
    struct userdata *u;

    pa_assert(m);

    if (!(u = m->userdata))
        return;

    if (u->sink)
        pa_sink_unlink(u->sink);

    if (u->thread) {
        pa_asyncmsgq_send(u->thread_mq.inq, NULL, PA_MESSAGE_SHUTDOWN, NULL, 0, NULL);
        pa_thread_free(u->thread);
    }

    /* the thread is gone (or never ran): close the stream here */
    close_stream(u);

    if (u->notify_event)
        m->core->mainloop->io_free(u->notify_event);
    if (u->notify_pipe[0] >= 0) close(u->notify_pipe[0]);
    if (u->notify_pipe[1] >= 0) close(u->notify_pipe[1]);

    pa_thread_mq_done(&u->thread_mq);

    if (u->sink)
        pa_sink_unref(u->sink);

    if (u->fdsem_item)
        pa_rtpoll_item_free(u->fdsem_item);
    if (u->fdsem)
        pa_fdsem_free(u->fdsem);

    if (u->rtpoll)
        pa_rtpoll_free(u->rtpoll);

    pa_xfree(u->ring);
    pa_xfree(u);
}
