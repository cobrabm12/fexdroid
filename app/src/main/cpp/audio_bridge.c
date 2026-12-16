// Phase 4 audio: PulseAudio in the rootfs renders into a FIFO (module-pipe-sink,
// s16le, 48 kHz, stereo); this thread reads the FIFO and plays it with AAudio.
//
// Buffers: the output stream holds BUFFER_MS of sound. With the low latency mode and its
// buffer of one or two bursts (2-4 ms) every delay of this thread was a gap in the sound, and
// on a loaded phone there were many. The FIFO is cut from the kernel's 64 KB (340 ms of
// sound, always full) to FIFO_BYTES, so the sound is not later than before.
#define _GNU_SOURCE
#include <aaudio/AAudio.h>
#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <pthread.h>
#include <poll.h>
#include <sys/eventfd.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>
#include <time.h>

#define TAG "fexdroid-audio"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

#define RATE 48000
#define CHANNELS 2
#define FRAME_BYTES (2 * CHANNELS)
#define BUFFER_MS 80
#define FIFO_BYTES 16384 // 85 ms

static struct {
    char fifo[512];
    pthread_t thread;
    int wake;
    int64_t retry_at;
    atomic_bool running;
    atomic_long frames;
    atomic_int xruns; // Gaps in the output since the stream was opened.
    atomic_int holes; // Short silences inside the sound that arrived (see count_holes).
    AAudioStream *stream;
} a;

// PulseAudio fills in silence when a program does not deliver its sound in time. Such a hole
// is a run of zero samples, 3 to 150 ms long, with sound right before and right after it;
// music and effects do not contain exact zeros for that long. Counted here so that a change
// (buffer sizes, the game's own settings) can be judged without listening.
struct silence { size_t zeros; bool sound_before; };

static void count_holes(struct silence *s, const int16_t *pcm, size_t frames) {
    for (size_t i = 0; i < frames; i++) {
        if (pcm[2 * i] == 0 && pcm[2 * i + 1] == 0) {
            s->zeros++;
            continue;
        }
        if (s->sound_before && s->zeros >= RATE * 3 / 1000 && s->zeros <= RATE * 150 / 1000) atomic_fetch_add(&a.holes, 1);
        s->zeros = 0;
        s->sound_before = true;
    }
    if (s->zeros > RATE * 150 / 1000) s->sound_before = false; // A pause, not a hole.
}

static AAudioStream *open_stream(void) {
    AAudioStreamBuilder *b = NULL;
    if (AAudio_createStreamBuilder(&b) != AAUDIO_OK) return NULL;
    AAudioStreamBuilder_setDirection(b, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_I16);
    AAudioStreamBuilder_setChannelCount(b, CHANNELS);
    AAudioStreamBuilder_setSampleRate(b, RATE);
    AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_NONE);
    AAudioStreamBuilder_setBufferCapacityInFrames(b, RATE * BUFFER_MS * 2 / 1000);
    AAudioStreamBuilder_setUsage(b, AAUDIO_USAGE_GAME);
    AAudioStream *s = NULL;
    aaudio_result_t r = AAudioStreamBuilder_openStream(b, &s);
    AAudioStreamBuilder_delete(b);
    if (r != AAUDIO_OK) { LOGE("openStream: %s", AAudio_convertResultToText(r)); return NULL; }
    AAudioStream_setBufferSizeInFrames(s, RATE * BUFFER_MS / 1000);
    r = AAudioStream_requestStart(s);
    if (r != AAUDIO_OK) {
        LOGE("requestStart: %s", AAudio_convertResultToText(r));
        AAudioStream_close(s);
        return NULL;
    }
    LOGI("AAudio stream: %d Hz, burst %d frames, buffer %d of %d frames", AAudioStream_getSampleRate(s),
         AAudioStream_getFramesPerBurst(s), AAudioStream_getBufferSizeInFrames(s), AAudioStream_getBufferCapacityInFrames(s));
    return s;
}

// Only the pump owns the stream after startup. Drain the FIFO during an outage
// so the game cannot block, and retry once per second while audio is arriving.
static void play_frames(const uint8_t *buf, int32_t frames) {
    if (!a.stream) {
        struct timespec now;
        clock_gettime(CLOCK_MONOTONIC, &now);
        int64_t ms = (int64_t)now.tv_sec * 1000 + now.tv_nsec / 1000000;
        if (ms < a.retry_at) return;
        a.stream = open_stream();
        if (!a.stream) {
            a.retry_at = ms + 1000;
            return;
        }
    }
    while (frames > 0) {
        aaudio_result_t w = AAudioStream_write(a.stream, buf, frames, 1000000000L);
        if (w <= 0) {
            // A timeout with zero progress must not spin on the same block.
            LOGE("AAudio write: %s", w ? AAudio_convertResultToText(w) : "timeout");
            AAudioStream_close(a.stream);
            a.stream = NULL;
            return;
        }
        atomic_fetch_add(&a.frames, w);
        buf += w * FRAME_BYTES;
        frames -= w;
    }
    atomic_store(&a.xruns, AAudioStream_getXRunCount(a.stream));
}

static void *pump(void *arg) {
    (void)arg;
    pthread_setname_np(pthread_self(), "fx-audio");
    struct pollfd fds[2] = { { a.wake, POLLIN, 0 }, { -1, POLLIN, 0 } };
    _Alignas(int16_t) uint8_t buf[FRAME_BYTES * 1024];
    while (atomic_load(&a.running)) {
        // Nonblocking open lets stop wake us even if PulseAudio never started.
        int fd = open(a.fifo, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
        if (fd < 0) {
            LOGE("open %s: %s", a.fifo, strerror(errno));
            poll(fds, 1, 1000);
            continue;
        }
        fds[1].fd = fd;
        struct silence silence = {0};
        int pipe_bytes = fcntl(fd, F_SETPIPE_SZ, FIFO_BYTES);
        LOGI("FIFO opened (%d bytes), streaming", pipe_bytes);
        size_t have = 0; // A new writer starts on a frame boundary.
        long reported = atomic_load(&a.frames);
        while (atomic_load(&a.running)) {
            int ready = poll(fds, 2, -1);
            if (ready < 0 && errno == EINTR) continue;
            if (ready < 0 || fds[0].revents) break;
            ssize_t n = read(fd, buf + have, sizeof buf - have);
            if (n < 0 && (errno == EINTR || errno == EAGAIN)) continue;
            if (n <= 0) break;  // writer closed (or error): reopen
            have += (size_t)n;
            size_t whole = have / FRAME_BYTES;
            if (whole) {
                count_holes(&silence, (const int16_t *)buf, whole);
                play_frames(buf, (int32_t)whole);
                long total = atomic_load(&a.frames);
                if (total - reported >= 30L * RATE) {
                    LOGI("%ld s played, %d output gaps, %d holes in the sound so far", total / RATE,
                         atomic_load(&a.xruns), atomic_load(&a.holes));
                    reported = total;
                }
            }
            size_t used = whole * FRAME_BYTES;
            have -= used;
            if (have && used) memmove(buf, buf + used, have);
        }
        close(fd);
        if (a.stream) {
            AAudioStream_close(a.stream);
            a.stream = NULL;
        }
    }
    return NULL;
}

// AudioBridge serializes start and stop. The worker alone owns AAudio, and
// opens it lazily on the first complete frame from PulseAudio.
static bool start_audio(const char *fifo) {
    if (atomic_load(&a.running) || strlen(fifo) >= sizeof a.fifo) return false;
    a.wake = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    if (a.wake < 0) return false;
    strcpy(a.fifo, fifo);
    a.retry_at = 0;
    atomic_store(&a.frames, 0);
    atomic_store(&a.xruns, 0);
    atomic_store(&a.holes, 0);
    atomic_store(&a.running, true);
    if (pthread_create(&a.thread, NULL, pump, NULL) != 0) {
        close(a.wake);
        atomic_store(&a.running, false);
        return false;
    }
    return true;
}

static void stop_audio(void) {
    if (!atomic_exchange(&a.running, false)) return;
    uint64_t one = 1;
    while (write(a.wake, &one, sizeof one) < 0 && errno == EINTR) {}
    pthread_join(a.thread, NULL);
    close(a.wake);
}

JNIEXPORT jboolean JNICALL
Java_ro_cobrabm_fexdroid_AudioBridge_startNative(JNIEnv *env, jclass cls, jstring fifo) {
    (void)cls;
    const char *path = (*env)->GetStringUTFChars(env, fifo, NULL);
    if (!path) return JNI_FALSE;
    bool ok = start_audio(path);
    (*env)->ReleaseStringUTFChars(env, fifo, path);
    return ok;
}

JNIEXPORT void JNICALL
Java_ro_cobrabm_fexdroid_AudioBridge_stopNative(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    stop_audio();
}

JNIEXPORT jlong JNICALL
Java_ro_cobrabm_fexdroid_AudioBridge_frames(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return atomic_load(&a.frames);
}

JNIEXPORT jint JNICALL
Java_ro_cobrabm_fexdroid_AudioBridge_gaps(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return atomic_load(&a.xruns);
}

JNIEXPORT jint JNICALL
Java_ro_cobrabm_fexdroid_AudioBridge_holes(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return atomic_load(&a.holes);
}
