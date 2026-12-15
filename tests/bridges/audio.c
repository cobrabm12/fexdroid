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
}
