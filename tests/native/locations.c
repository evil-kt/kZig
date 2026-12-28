#include "locations.h"
#include <assert.h>
#ifdef NDEBUG
#error "native checks require assertions"
#endif

static const int expected[] = {1, 11, 1, 1, 20, 1};
static unsigned count;
int32_t step(int32_t n) {
    assert(count < sizeof expected / sizeof *expected);
    assert(n == expected[count++]);
    return n;
}

int main(void) {
    assert(nested_slots() == 42 && kzig_last_error() == 0);
    assert(count == 6);
    for (int i = 0; i < 100; ++i) assert(retained_slot() == 42 && kzig_last_error() == 0);
    invalid_slot(-1);
    assert(kzig_last_error() == 12);
    invalid_slot(1);
    assert(kzig_last_error() == 12);
    assert(count == 6);
    return 0;
}
