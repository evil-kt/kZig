#include "placement.h"
#include <stdint.h>
#include <stdio.h>
#include <time.h>

static uint64_t nanos(void) {
    struct timespec value;
    if (clock_gettime(CLOCK_MONOTONIC, &value)) return 0;
    return (uint64_t)value.tv_sec * UINT64_C(1000000000) + value.tv_nsec;
}

int main(void) {
    if (stack_value(41) != 42 || cleanup(42) != 42 || batch(10) != 45) return 1;
    for (int pass = -2; pass < 11; ++pass) {
        int64_t total = 0;
        uint64_t start = nanos();
        for (int i = 0; i < 200; ++i) total += batch(256);
        if (total != 6528000) return 2;
        if (pass >= 0) printf("%llu\n", (unsigned long long)(nanos() - start));
    }
    return 0;
}
