#include "snapshot.h"
#include <stdint.h>

static int inside;
static unsigned violation;
static unsigned events;
static unsigned activity;

void kzig_trace(uint32_t n) {
    if (n == 3) ++inside;
    if (n == 4) --inside;
    events = events * 10 + n;
}

void kzig_gc_event(uint32_t n) {
    if (inside) violation |= 1u << n;
    ++activity;
}

int main(void) {
    if (snapshot(40) != 42 || kzig_last_error() || events != 1342) return 1;
    events = 0;
    if (copy_out(40) != 42 || kzig_last_error() || events != 13472) return 2;
    events = 0;
    if (snapshot_nomem(40) != 0 || kzig_last_error() != 10 || events != 12) return 3;
    events = 0;
    if (snapshot_scalar(40) != 42 || kzig_last_error() || events != 1342) return 4;
    events = 0;
#ifdef KZIG_STRESS
    const int count = 256;
#else
    const int count = 20000;
#endif
    if (deep(count) != count + 1 || kzig_last_error() || events != 1342) return 5;
    events = 0;
    if (snapshot_list() != 42 || kzig_last_error() || events != 1342) return 7;
    const int sizes[] = {1, 8, 15, 16, 17, 32, 33, 64, 128};
    for (unsigned i = 0; i < sizeof sizes / sizeof *sizes; ++i) {
        events = 0;
        if (snapshot_ring(sizes[i]) != 42 || kzig_last_error() || events != 1342) return 8;
    }
    if (inside || violation || !activity) return 6;
    return 0;
}
