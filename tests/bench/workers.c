#define _POSIX_C_SOURCE 200809L
#include "workers.h"
#include <inttypes.h>
#include <stdio.h>
#include <stdlib.h>
#include <time.h>

static uint64_t timestamp(void) {
    struct timespec t;
    if (clock_gettime(CLOCK_MONOTONIC, &t)) abort();
    return UINT64_C(1000000000) * (uint64_t)t.tv_sec + (uint64_t)t.tv_nsec;
}
static int cmp(const void *x, const void *y) {
    uint64_t a = *(const uint64_t *)x;
    uint64_t b = *(const uint64_t *)y;
    return (a > b) - (a < b);
}

int main(void) {
    enum { N = 21 };
    const int steps[] = {0, 10000, 100000, 1000000};
    int32_t (*const implementations[])(int32_t, int32_t, int32_t) = {serial, parallel};
    puts("count,steps_each,serial_ns,parallel_ns,speedup");
    for (int n = 1; n <= 8; n *= 2) {
        for (size_t s = 0; s < sizeof steps / sizeof *steps; ++s) {
            uint64_t times[2][N];
            for (int pass = 0; pass < N + 3; ++pass) {
                int32_t answers[2];
                for (int k = 0; k < 2; ++k) {
                    const int mode = (k + pass) % 2;
                    uint64_t start = timestamp();
                    answers[mode] = implementations[mode](n, steps[s], pass + 1);
                    uint64_t end = timestamp();
                    if (kzig_last_error()) return 1;
                    if (pass >= 3) times[mode][pass-3] = end - start;
                }
                if (answers[0] != answers[1]) return 2;
            }
            qsort(times[0], N, sizeof(uint64_t), cmp);
            qsort(times[1], N, sizeof(uint64_t), cmp);
            printf("%d,%d,%" PRIu64 ",%" PRIu64 ",%.3f\n", n, steps[s],
                   times[0][N/2], times[1][N/2], (double)times[0][N/2] / times[1][N/2]);
        }
    }
}
