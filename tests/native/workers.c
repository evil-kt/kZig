#include "workers.h"
#include <stddef.h>
#include <stdatomic.h>
#include <string.h>

static _Atomic unsigned finished;
static _Atomic int count;
static _Atomic int injected;

void record_worker(int32_t i) {
    atomic_fetch_or(&finished, 1u << i);
    ++count;
}

bool kzig_fail_worker_start(size_t i) {
    return injected && i == 2;
}

int main(void) {
    for (int i = 0; i < 8; ++i) {
        if (worker_sum(9) != 42 || kzig_last_error()) return 1;
        if (worker_cleanup() != 2 || kzig_last_error()) return 2;
        count = 0;
        finished = 0;
        if (worker_failure() != 42 || kzig_last_error() || finished != 31 || count != 5) return 3;
    }
    count = 0;
    finished = 0;
    injected = 1;
    if (worker_start(6) != 0 || kzig_last_error() != 5 || finished != 3 || count != 2) return 4;
    injected = 0;
    if (worker_start(0) != 0 || kzig_last_error() || count != 2) return 5;
    if (worker_start(-1) || kzig_last_error() != 4) return 6;
    if (worker_start(65) || kzig_last_error() != 4) return 7;
    if (worker_start(4) != 4 || kzig_last_error() || count != 6 || finished != 15) return 8;
    if (worker_uncaught(1) || kzig_last_error() != 5) return 9;
    if (kzig_last_trace_size() != 2 || !strstr(kzig_trace_function(0), "<worker>")) return 10;
    if (worker_uncaught(9) != 3 || kzig_last_error()) return 11;
    return 0;
}
