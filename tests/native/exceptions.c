#include "exceptions.h"
#include <stdint.h>

static uint64_t events;
void kzig_trace(uint32_t code) { events = events * 10 + code; }

int main(void) {
    if (choose(0) != 43 || kzig_last_error()) return 1;
    if (choose(-1) != 0 || kzig_last_error()) return 2;
    if (choose(1) != 43 || kzig_last_error()) return 3;
    if (override_result(1) != 12 || kzig_last_error()) return 4;
    if (override_result(2) != 42 || kzig_last_error()) return 5;
    if (override_result(0) != 0 || kzig_last_error() != 5) return 6;
    if (rethrow() != 42 || kzig_last_error()) return 7;
    events = 0;
    if (arena_failure(0) != -2 || events != 12 || kzig_last_error()) return 8;
    events = 0;
    if (arena_failure(1) != -3 || events != 172 || kzig_last_error()) return 9;
    events = 0;
    if (arena_failure(2) != 21 || events != 172 || kzig_last_error()) return 10;
    events = 0;
    if (exhausted(2) != 42 || events != 1342 || kzig_last_error()) return 11;
    if (arithmetic(0) != -7 || arithmetic(1) != 42) return 12;
    if (bounds(0) != 42 || bounds(1) != -8 || bounds(-1) != -8) return 13;
    if (loop_cleanup() != 32 || kzig_last_error()) return 14;
    for (int i = -32; i < 32; ++i) {
        if (exception_message(i) != 42 || kzig_last_error()) return 15;
    }
    events = 0;
    if (terminal_arena() != 42 || kzig_last_error() || events != 12) return 16;
    events = 0;
    if (terminal_strict() != 42 || kzig_last_error() || events != 1342) return 17;
    events = 0;
    if (terminal_uncaught() != 0 || kzig_last_error() != 3 || events != 12) return 18;
    return 0;
}
