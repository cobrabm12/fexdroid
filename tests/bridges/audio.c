// Android executable. Wrap AAudio at link time to force short writes and outages.
#include "../../app/src/main/cpp/audio_bridge.c"
#include <assert.h>

static uint8_t samples[12 * FRAME_BYTES];
static int calls, closed, opens;
static int32_t result;
static const uint8_t *expected;

aaudio_result_t __wrap_AAudioStream_write(AAudioStream *stream, const void *buf,
                                         int32_t frames, int64_t timeout) {
    assert(stream && buf == expected && timeout > 0);
    calls++;
    if (result <= 0) return result;
    int32_t n = frames < result ? frames : result;
    expected += n * FRAME_BYTES;
    return n;
}
aaudio_result_t __wrap_AAudioStream_close(AAudioStream *stream) {
    assert(stream);
    closed++;
    return AAUDIO_OK;
}
int32_t __wrap_AAudioStream_getXRunCount(AAudioStream *stream) {
    assert(stream);
    return 7;
}
aaudio_result_t __wrap_AAudio_createStreamBuilder(AAudioStreamBuilder **builder) {
    (void)builder;
    opens++;
    return AAUDIO_ERROR_UNAVAILABLE;
}

// Use an anonymous pipe: the adb shell cannot create a named FIFO in /data/local/tmp.
static void lifecycle(void) {
    int pair[2];
    assert(pipe(pair) == 0);
    char path[64];
    snprintf(path, sizeof path, "/proc/self/fd/%d", pair[0]);
    alarm(10); // An idle writer must not leave stop blocked on a read.
    for (int i = 0; i < 50; i++) {
        assert(start_audio(path));
        assert(!start_audio(path));
        assert(a.running && !a.frames && !a.xruns && !a.holes);
        usleep(3000);
        stop_audio();
        stop_audio();
        assert(!a.running && !a.stream);
        assert(fcntl(a.wake, F_GETFD) == -1 && errno == EBADF);
    }
    assert(start_audio("/nonexistent/fex-audio-test"));
    usleep(10000);
    stop_audio();
    alarm(0);
    close(pair[0]);
    close(pair[1]);
    puts("PASS: 50 idle restarts, counter reset, duplicate stop and missing FIFO");
}

int main(void) {
    a.stream = (AAudioStream *)samples;
    expected = samples;
    result = 5;
    play_frames(samples, 12);
    assert(expected == samples + sizeof samples && calls == 3 && a.frames == 12 && a.xruns == 7);
    expected = samples;
    result = 0;
    play_frames(samples, 12);
    assert(!a.stream && closed == 1 && calls == 4 && a.frames == 12);
    play_frames(samples, 12);
    assert(opens == 1 && !a.stream);
    a.stream = (AAudioStream *)samples;
    result = AAUDIO_ERROR_DISCONNECTED;
    play_frames(samples, 12);
    assert(!a.stream && calls == 5 && closed == 2 && a.frames == 12);
    puts("PASS: partial writes, timeout, failed reopen and disconnect");
    lifecycle();
}
