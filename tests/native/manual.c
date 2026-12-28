#include "manual.h"
#include <stddef.h>

extern void kztest_reset(void);
extern size_t kztest_bytes_used(void);
static int allocated, released;
void kzig_trace(uint32_t code) {
    if (code == 5) ++allocated;
    if (code == 6) ++released;
}

int main(void) {
    if (retained(40) != 42 || kzig_last_error()) return 1;
    if (allocated != 1 || released != 1 || kztest_bytes_used() != 0) return 2;
    if (dropped() != 42 || !kztest_bytes_used() || released != 1) return 3;
    kztest_reset();
    if (partial() != 0 || kzig_last_error() != 10) return 4;
    if (allocated != 3 || released != 2 || kztest_bytes_used() != 0) return 5;
    return 0;
}
