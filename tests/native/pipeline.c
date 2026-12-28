#include "pipeline.h"
static int calls;
int32_t observe(int32_t n) { calls += 1; return n; }
int main(void) {
    if (work(6) != 177 || kzig_last_error()) return 1;
    if (work(0) != 0 || kzig_last_error()) return 2;
    if (scoped(39) != 42) return 3;
    if (!booleans(5) || booleans(2)) return 4;
    if (make(0) != 126 || kzig_last_error()) return 5;
    if (unused() != 42 || kzig_last_error()) return 6;
    if (shortCircuit() != 42 || calls != 9) return 7;
    if (pipeline_stress(20) != 200 || kzig_last_error()) return 8;
    return 0;
}
