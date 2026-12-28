#include "arenas.h"
#include <stdint.h>

static uint64_t events;
static unsigned inside = 0;
static uint32_t violations = 0;
static unsigned observed = 0;
void kzig_gc_event(uint32_t kind) {
    ++observed;
    if (inside) violations |= (1u << kind);
}
void kzig_trace(uint32_t code) {
    if (code == 3) ++inside;
    if (code == 4) --inside;
    events = events * 10 + code;
}

int main(void) {
    int32_t channel = 41;
    if (isolated((int64_t)(intptr_t)&channel) != 42 || channel != 42 || events != 1342) return 1;
    events = 0;
    if (scopes(18) != 42 || events != UINT64_C(51342172126)) return 2;
    events = 0;
    if (nested(40) != 42 || events != 1122) return 3;
    events = 0;
    if (empty() != 42 || events != 12) return 4;
    events = 0;
    if (early(1) != 42 || events != 12) return 5;
    events = 0;
    if (early(2) != 30 || events != 12) return 6;
    events = 0;
    if (strict_complete(40) != 42 || events != 13472) return 7;
    uint8_t region[112] = {0};
    region[7] = 0x55;
    region[104] = 0xaa;
    events = 0;
    if (caller_buffer((int64_t)(intptr_t)&region[8]) != 42 || events != 1342) return 8;
    if (region[7] != 0x55 || region[104] != 0xaa) return 9;
    if (caller_buffer(0) != 0 || kzig_last_error() != 4) return 10;
    if (touch_gc() < 0 || observed == 0 || inside != 0 || violations != 0) return 11;
    return 0;
}
