// cc -std=c17 -O2 -Wall -Wextra -Werror tests/bridges/pixels.c -o /tmp/pixels && /tmp/pixels
#include <assert.h>
#include <stdio.h>
#include "../../app/src/main/cpp/display_pixels.h"

int main(void) {
    uint32_t src[4098], dst[4098], direct[4098], seed = 42;
    for (unsigned i = 0; i < 4098; ++i)
        src[i] = seed = seed * 1664525u + 1013904223u;
    for (unsigned n = 0; n <= 4096; ++n) {
        dst[0] = dst[n + 1] = 123;
        direct[0] = direct[n + 1] = 123;
        copy_direct(direct + 1, src + 1, n);
        assert(direct[0] == 123 && direct[n + 1] == 123);
        uint32_t sum = copy_row(dst + 1, src + 1, n);
        assert(dst[0] == 123 && dst[n + 1] == 123);
        for (unsigned i = 1; i <= n; ++i) {
            uint32_t p = src[i];
            sum -= p;
            assert(direct[i] == dst[i]);
            assert(dst[i] == (0xff000000u | ((p & 255) << 16) | (p & 0xff00) | ((p >> 16) & 255)));
        }
        assert(sum == 0);
    }
    const int32_t offsets[] = {INT32_MIN, -30, -15, -14, -1, 0, 1, 16, 17, INT32_MAX};
    for (unsigned i = 0; i < sizeof offsets / sizeof offsets[0]; ++i) {
        struct frame_span s = frame_span(offsets[i], 15, 17);
        assert(s.src + s.count <= 15 && s.dst + s.count <= 17);
        fill_black(dst, 17);
        copy_row(dst + s.dst, src + s.src, s.count);
        for (int x = 0; x < 17; ++x) {
            int64_t sx = (int64_t)x - offsets[i];
            if (sx < 0 || sx >= 15) assert(dst[x] == 0xff000000u);
            else assert(x >= (int)s.dst && x < (int)(s.dst + s.count) && x - s.dst + s.src == sx);
        }
    }
    puts("PASS: 4097 row widths, checksums, guard pixels and clipping");
}
