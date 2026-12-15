#pragma once
#include <stdint.h>
#if defined(__aarch64__)
#include <arm_neon.h>
#endif

// X and Mesa's frames are B,G,R,X; the window wants R,G,B,A: swap R and B, alpha opaque.
// Returns the 32-bit wrap-around sum of the source pixels (the change detection's row sum).
static inline uint32_t copy_row(uint32_t *dst, const uint32_t *src, uint32_t n) {
    uint32_t x = 0, sum = 0;
#if defined(__aarch64__)
    uint32x4_t acc = vdupq_n_u32(0);
    const uint32x4_t opaque = vdupq_n_u32(0xff000000u);
    for (; x + 16 <= n; x += 16) {
        // Four independent loads, shared by conversion and the X screen checksum.
        #pragma unroll
        for (unsigned i = 0; i < 16; i += 4) {
            // B G R X -> X R G B -> R G B FF on little-endian ARM64.
            uint32x4_t pixels = vld1q_u32(src + x + i);
            acc = vaddq_u32(acc, pixels);
            uint32x4_t reversed = vreinterpretq_u32_u8(vrev32q_u8(vreinterpretq_u8_u32(pixels)));
            vst1q_u32(dst + x + i, vsriq_n_u32(opaque, reversed, 8));
        }
    }
    sum = vaddvq_u32(acc);
#endif
    for (; x < n; x++) {
        const uint32_t p = src[x];
        dst[x] = (p & 0xff00ff00u) | ((p & 0xffu) << 16) | ((p >> 16) & 0xffu) | 0xff000000u;
        sum += p;
    }
    return sum;
}

// Keep the measured 16-pixel interleaved path for direct game frames.
// No change detection here, so no need for a checksum.
static inline void copy_direct(uint32_t *dst, const uint32_t *src, uint32_t n) {
    uint32_t x = 0;
#if defined(__aarch64__)
    const uint8x16_t opaque = vdupq_n_u8(0xff);
    for (; x + 16 <= n; x += 16) {
        uint8x16x4_t p = vld4q_u8((const uint8_t *)(src + x));
        uint8x16x4_t q = { { p.val[2], p.val[1], p.val[0], opaque } };
        vst4q_u8((uint8_t *)(dst + x), q);
    }
#endif
    copy_row(dst + x, src + x, n - x);
}

static void fill_black(uint32_t *dst, uint32_t n) {
    for (uint32_t x = 0; x < n; x++) dst[x] = 0xff000000u;
}

// Clip once per frame. Never form a source pointer for a fully hidden row.
struct frame_span { uint32_t dst, src, count; };

static inline struct frame_span frame_span(int32_t left, uint32_t width, uint32_t cols) {
    int64_t start = left < 0 ? 0 : left;
    int64_t end = (int64_t)left + width;
    if (end > cols) end = cols;
    if (end <= start) return (struct frame_span){0};
    return (struct frame_span){(uint32_t)start, (uint32_t)(start - left), (uint32_t)(end - start)};
}
