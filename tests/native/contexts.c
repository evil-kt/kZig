#include "contexts.h"

static int inside, isolated, allocations, violations;
void kzig_trace(uint32_t code) {
    if (code == 1) ++inside;
    if (code == 2) --inside;
    if (code == 3) ++isolated;
    if (code == 4) --isolated;
}
void kzig_gc_event(uint32_t code) {
    if (code == 1) ++allocations;
    if (isolated) ++violations;
}

int main(void) {
    if (bounded(33) != 42 || kzig_last_error()) return 1;
    if (regional(33) != 42 || kzig_last_error()) return 2;
    if (violations || allocations || inside || isolated) return 3;
    if (managed(33) != 42 || kzig_last_error() || allocations < 6) return 4;
    if (nested_copy(40) != 42 || kzig_last_error()) return 5;
    return 0;
}
