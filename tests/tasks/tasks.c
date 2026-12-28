#include "tasks.h"
static int calls;
void record(int32_t step) { calls = calls * 10 + step; }

int main(void) {
    if (alternate(40) != 42 || kzig_last_error() || calls != 123456) return 1;
    calls = 0;
    if (cancel_oldest() != 42 || kzig_last_error() || calls != 12) return 2;
    calls = 0;
    if (abandon() != 42 || kzig_last_error() || calls != 12) return 3;
    calls = 0;
    if (error_after_yield(-1) != -5 || error_after_yield(0) != -6 || error_after_yield(1) != 42) return 4;
    if (calls != 777 || kzig_last_error()) return 5;
    calls = 0;
    if (unstarted() != 42 || kzig_last_error() || calls != 0) return 6;
    if (mutable_frame(40) != 42 || kzig_last_error()) return 7;
    return 0;
}
