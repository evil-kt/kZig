#include "failures.h"

int main(void) {
    if (override_ok(10) != 42 || kzig_last_error()) return 1;
    if (override_bad(42) != 0 || kzig_last_error() != 5) return 2;
    if (negative(-1) != -42 || negative(1) != 1 || kzig_last_error()) return 3;
    if (bad_capacity(-1) != -42 || kzig_last_error()) return 4;
    if (empty_first() != -42 || empty_last() != -42 || kzig_last_error()) return 5;
    if (nested_cleanup(0) != 12345 || nested_cleanup(1) != 1235) return 6;
    return 0;
}
