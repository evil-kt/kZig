#include "partial.h"
#include <stdint.h>
#include <stdio.h>

static uint32_t series(uint32_t x, uint32_t m, uint32_t steps) {
    for (uint32_t i = 1; i <= steps; ++i) x = x * m + i;
    return x;
}

static int check(int32_t n) {
    uint32_t value = 15u, reads = 0;
    for (int d = -1; d <= 1; ++d) {
        uint32_t x = (uint32_t)n + (uint32_t)d;
        uint32_t a = x, b = x;
        for (int j = 0; j < 5 && a > 0 && a <= INT32_MAX; ++j) a = (a ^ (a >> 8)) * 17u + 5u;
        for (int j = 0; j < 3; ++j) b = (b ^ (b >> 10)) * 31u + 1u;
        uint32_t branch = x > 0 && x <= INT32_MAX ? (x * 3u + 2u) * 5u + 7u : (x * 7u + 5u) * 3u + 2u;
        value += a + b + branch + series(x, 3, 6);
        reads += series(x, 31, 5);
    }
    if ((uint32_t)exercise(n) != value || kzig_last_error()) return 1;
    if ((uint32_t)effects(n) != reads || kzig_last_error()) return 2;
    return 0;
}

int main(void) {
    for (int i = -1024; i <= 1024; ++i) {
        int result = check(i);
        if (result) { fprintf(stderr, "failed %d at %d\n", result, i); return result; }
    }
    if (check(INT32_MIN) || check(INT32_MAX)) return 3;
    puts("PASS 2051 scalar region and evaluation order checks");
}
