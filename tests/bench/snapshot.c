#define _POSIX_C_SOURCE 200809L
#include "snapshot.h"
#include <inttypes.h>
#include <stdio.h>
#include <stdlib.h>
#include <time.h>

int64_t ticks(void) {
    struct timespec t;
    if (clock_gettime(CLOCK_MONOTONIC, &t)) abort();
    return (int64_t)t.tv_sec * INT64_C(1000000000) + t.tv_nsec;
}

int32_t consume(int32_t a, int32_t b) { return a + b; }

static int cmp(const void *a, const void *b) {
    int64_t x = *(const int64_t *)a, y = *(const int64_t *)b;
    return (x > y) - (x < y);
}

int main(void) {
    const int sizes[] = {1, 8, 16, 17, 32, 33, 64, 128, 1024, 8192};
    const char *names[] = {"graph", "scalars", "manual"};
    printf("nodes,method,iterations,median_ns_per_iteration\n");
    for (unsigned i = 0; i < sizeof sizes / sizeof *sizes; ++i) {
        int64_t samples[3][21];
        const int rounds[] = {8192 / sizes[i] + 16, 100000, 100000};
        for (int pass = 0; pass < 24; ++pass) {
            for (int j = 0; j < 3; ++j) {
                int m = (j+pass)%3;
                int64_t duration = measure_snapshot(sizes[i], rounds[m], m);
                if (kzig_last_error() || duration < 0) return 1;
                if (pass >= 3) samples[m][pass-3] = duration;
            }
        }
        for (int m = 0; m < 3; ++m) {
            qsort(samples[m], 21, sizeof(int64_t), cmp);
            printf("%d,%s,%d,%.3f\n", sizes[i], names[m], rounds[m], (double)samples[m][10] / rounds[m]);
        }
    }
}
