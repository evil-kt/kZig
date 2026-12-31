#define _POSIX_C_SOURCE 200809L
#include "bench.h"
#include <inttypes.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <time.h>

static uint64_t nanos(void) {
    struct timespec t;
#ifdef KZIG_THREAD_TIME
    if (clock_gettime(CLOCK_THREAD_CPUTIME_ID, &t)) exit(2);
#else
    if (clock_gettime(CLOCK_MONOTONIC, &t)) exit(2);
#endif
    return (uint64_t)t.tv_sec * UINT64_C(1000000000) + (uint64_t)t.tv_nsec;
}

// The same eight inputs are used in every cycle, regardless of calibration.
// Keep the clock, process startup and the independent oracle outside the kernel.
static uint32_t cycle(uint32_t seed, int rounds) {
    uint32_t hash = 2166136261u;
    for (int i = 0; i < 8; ++i) {
        seed = seed * 22695477u + 1u;
#ifdef KZIG_CHAIN
        (void)rounds;
        int32_t answer = bench((int32_t)seed);
#else
        int32_t answer = bench((int32_t)seed, rounds);
#endif
#if HAS_ERROR
        if (kzig_last_error()) exit(3);
#endif
        hash = (hash ^ (uint32_t)answer) * 16777619u;
    }
    return hash;
}

int main(int argc, char **argv) {
    if (argc != 4) return 1;
    int rounds = atoi(argv[1]);
    int cycles = atoi(argv[2]);
    uint32_t seed = (uint32_t)strtoul(argv[3], NULL, 10);
    if (rounds < 0 || cycles < 1) return 1;
    uint32_t expected = cycle(seed, rounds);
    if (cycle(seed, rounds) != expected) return 4;
    uint64_t start = nanos();
    for (int i = 0; i < cycles; ++i)
        if (cycle(seed, rounds) != expected) return 5;
    uint64_t elapsed = nanos() - start;
    printf("%" PRIu32 " %" PRIu64 "\n", expected, elapsed);
    return 0;
}
